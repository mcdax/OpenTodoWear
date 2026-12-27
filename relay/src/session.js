// @ts-check
// One sign-in session: a mailbox for one question and one answer at a time, for at most SESSION_SECONDS.
// Reached only through the front Worker (index.js), which has already checked the sid, the token, the origin and
// the rate limits, and has read the whole POST body. The object never sees a token, and it cannot read what it
// stores. State lives in storage only (the object hibernates).
import { DurableObject } from "cloudflare:workers";
import {
  ALARM_RETRY_MS,
  CLOSE_DONE,
  CLOSE_EXPIRED,
  CLOSE_PROTOCOL,
  CLOSE_REPLACED,
  ENVELOPE_BYTES,
  ROUNDS,
  SESSION_SECONDS,
  readCapped,
  roundNumber,
  secondsLeft,
  sha256Hex,
} from "./protocol.js";

/**
 * `round` is the latest round with a question (0: none yet), `answered` whether its answer is stored.
 * "closed" is after the last answer: that one stays readable until the session expires.
 * @typedef {"open" | "closed" | "cancelled"} State
 * @typedef {{ state: State, expires: number, generation: number, round: number, answered: boolean, digest: string }} Meta
 * @typedef {{ generation: number, expires: number, sent: number }} Attachment
 */

const META = "meta";
const QUESTION = "question";
const ANSWER = "answer";

/** @param {number} status */
function reply(status) {
  return new Response(null, { status });
}

export class SignInSession extends DurableObject {
  /** @returns {Meta | undefined} */
  meta() {
    return this.ctx.storage.kv.get(META);
  }

  /**
   * The session as it is now: expired sessions are cleaned up here as well, in case the alarm is late.
   * @returns {Promise<Meta | undefined>}
   */
  async current() {
    const meta = this.meta();
    if (meta && Date.now() >= meta.expires) {
      await this.expire();
      return undefined;
    }
    return meta;
  }

  /** Closes every socket with 4000 and deletes everything, the alarm included. */
  async expire() {
    for (const ws of this.ctx.getWebSockets()) closeQuietly(ws, CLOSE_EXPIRED, "expired");
    await this.ctx.storage.deleteAll();
  }

  /** @param {Request} request */
  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/watch") return this.watch(url.searchParams.get("mode"));
    const round = roundNumber(url.pathname.slice(1));
    if (round === null) return reply(404);
    return request.method === "POST" ? this.ask(round, request) : this.answer(round);
  }

  /** @param {string | null} mode */
  async watch(mode) {
    const found = await this.current();
    if (!found && mode !== "create") return reply(404);
    if (found && found.state !== "open") return reply(410);

    // Attach: a newer socket replaces every older one. A new session is written once, with its first socket.
    /** @type {Meta} */
    const meta = found
      ? { ...found, generation: found.generation + 1 }
      : {
          state: "open", expires: Date.now() + SESSION_SECONDS * 1000, generation: 1,
          round: 0, answered: false, digest: "",
        };
    this.ctx.storage.kv.put(META, meta);
    if (!found) await this.ctx.storage.setAlarm(meta.expires);
    for (const old of this.ctx.getWebSockets()) closeQuietly(old, CLOSE_REPLACED, "replaced");

    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    /** @type {Attachment} */
    const attachment = { generation: meta.generation, expires: meta.expires, sent: 0 };
    server.serializeAttachment(attachment);
    // The last answered round tells a watch that comes back whether its answer arrived.
    const answered = meta.answered ? meta.round : Math.max(0, meta.round - 1);
    server.send(`ready ${Math.max(1, secondsLeft(meta.expires, Date.now()))} ${answered}`);
    this.push(meta);
    return new Response(null, { status: 101, webSocket: client });
  }

  /**
   * The page asks: the first question for a round is kept, the same bytes again are welcome, others are not.
   * @param {number} round
   * @param {Request} request
   */
  async ask(round, request) {
    // The body first, with a hard cap. The front Worker has read and checked it already (with a deadline, so a
    // slow upload never keeps this object busy); the object does not rely on that.
    const body = await readCapped(request.body, ENVELOPE_BYTES);
    if (typeof body === "string") return reply(413);
    if (body.length !== ENVELOPE_BYTES) return reply(400);
    const digest = await sha256Hex(body);

    // From here on no `await` until the decision is written: two questions, a cancel or the alarm cannot slip in
    // between the check and the write, so the first question of a round wins.
    const meta = this.meta();
    if (!meta || Date.now() >= meta.expires) {
      if (meta) await this.expire(); // the alarm is late; the decision is already made
      return reply(404);
    }
    if (meta.state === "cancelled") return reply(410);
    if (round === meta.round) {
      if (digest !== meta.digest) return reply(409);
      this.push(meta);
      return reply(202);
    }
    if (meta.state === "closed") return reply(410);
    if (round !== meta.round + 1 || (meta.round > 0 && !meta.answered)) return reply(409);
    /** @type {Meta} */
    const next = { ...meta, round, answered: false, digest };
    this.ctx.storage.kv.delete(ANSWER);
    this.ctx.storage.kv.put(QUESTION, body);
    this.ctx.storage.kv.put(META, next);
    this.push(next);
    return reply(202);
  }

  /**
   * The page fetches the answer of the round it asked. Questions are never given out here.
   * @param {number} round
   */
  async answer(round) {
    const meta = await this.current();
    if (!meta) return reply(404);
    if (meta.state === "cancelled") return reply(410);
    if (round === meta.round) {
      const envelope = meta.answered ? this.ctx.storage.kv.get(ANSWER) : undefined;
      if (!envelope) return reply(202);
      return new Response(/** @type {Uint8Array} */ (envelope), {
        headers: { "Content-Type": "application/octet-stream" },
      });
    }
    // The round that comes next: nobody has asked yet, and the session is there.
    if (meta.state === "open" && round === meta.round + 1 && (meta.round === 0 || meta.answered)) return reply(204);
    return reply(409);
  }

  /**
   * Sends the open question to the current socket, once per socket.
   * @param {Meta} meta
   */
  push(meta) {
    if (meta.state !== "open" || meta.round === 0 || meta.answered) return;
    const question = this.ctx.storage.kv.get(QUESTION);
    if (!question) return;
    for (const ws of this.ctx.getWebSockets()) {
      /** @type {Attachment | null} */
      const a = ws.deserializeAttachment();
      if (!isCurrent(a, meta) || a.sent === meta.round || ws.readyState !== WebSocket.OPEN) continue;
      const frame = new Uint8Array(1 + ENVELOPE_BYTES);
      frame[0] = meta.round;
      frame.set(/** @type {Uint8Array} */ (question), 1);
      try {
        ws.send(frame);
      } catch {
        return; // the watch gets it when it connects again
      }
      ws.serializeAttachment({ ...a, sent: meta.round });
    }
  }

  /**
   * @param {WebSocket} ws
   * @param {string | ArrayBuffer} message
   */
  async webSocketMessage(ws, message) {
    /** @type {Attachment | null} */
    const a = ws.deserializeAttachment();
    const meta = await this.current();
    // A frame from a replaced socket (or after the session ended) must not change anything.
    if (!meta || !isCurrent(a, meta)) {
      closeQuietly(ws, meta ? CLOSE_REPLACED : CLOSE_EXPIRED, meta ? "replaced" : "expired");
      return;
    }
    if (typeof message === "string") {
      if (message !== "cancel" || meta.state !== "open") {
        closeQuietly(ws, CLOSE_PROTOCOL, "protocol error");
        return;
      }
      this.ctx.storage.kv.delete(QUESTION);
      this.ctx.storage.kv.delete(ANSWER);
      this.ctx.storage.kv.put(META, { ...meta, state: "cancelled" });
      closeQuietly(ws, CLOSE_DONE, "done");
      return;
    }
    const frame = new Uint8Array(message);
    const [round, last] = frame;
    if (frame.length !== 2 + ENVELOPE_BYTES || last > 1 || meta.state !== "open" || meta.round === 0
      || round !== meta.round) {
      closeQuietly(ws, CLOSE_PROTOCOL, "protocol error");
      return;
    }
    if (!meta.answered) {
      const closed = last === 1 || round === ROUNDS;
      this.ctx.storage.kv.delete(QUESTION);
      this.ctx.storage.kv.put(ANSWER, frame.slice(2));
      this.ctx.storage.kv.put(META, { ...meta, answered: true, state: closed ? "closed" : "open" });
      ws.send(`stored ${round}`);
      if (closed) closeQuietly(ws, CLOSE_DONE, "done");
    } else {
      // The answer again (the first "stored" did not arrive): the stored one stays.
      ws.send(`stored ${round}`);
    }
  }

  /** @param {WebSocket} ws */
  async webSocketClose(ws) {
    closeQuietly(ws, CLOSE_DONE, "");
  }

  /** @param {WebSocket} ws */
  async webSocketError(ws) {
    closeQuietly(ws, CLOSE_DONE, "");
  }

  async alarm() {
    try {
      const meta = this.meta();
      if (meta && Date.now() < meta.expires) {
        await this.ctx.storage.setAlarm(meta.expires); // early alarm: wait for the real expiry
        return;
      }
      await this.expire();
    } catch {
      // The platform retries a failed alarm only a few times; re-arm instead of relying on that.
      await this.ctx.storage.setAlarm(Date.now() + ALARM_RETRY_MS);
    }
  }
}

/**
 * Whether a socket is the session's current one. The generation alone is not enough: a session created again
 * under the same sid after its expiry counts from 1 again, but has another expiry.
 * @param {Attachment | null} a
 * @param {Meta} meta
 * @returns {a is Attachment}
 */
function isCurrent(a, meta) {
  return a !== null && a.generation === meta.generation && a.expires === meta.expires;
}

/**
 * @param {WebSocket} ws
 * @param {number} code
 * @param {string} reason
 */
function closeQuietly(ws, code, reason) {
  try {
    ws.close(code, reason);
  } catch {
    // already closing or closed
  }
}
