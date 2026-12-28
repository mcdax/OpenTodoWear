// The dialogue: questions from the page, answers from the watch, and what happens when either of them drops out.
import { describe, expect, it } from "vitest";
import { ROUNDS } from "../src/protocol.js";
import { answer, answerFrame, ask, call, envelope, newSession, sameBytes, stored, watch } from "./helpers.js";

/** A session with the watch connected and its `ready` read. */
async function connected() {
  const s = await newSession();
  const { socket } = await watch(s);
  if (!socket) throw new Error("no socket");
  expect(await socket.next()).toBe("ready 600 0");
  return { s, socket };
}

/** @param {any} socket @param {number} round @param {Uint8Array} question */
async function expectQuestion(socket, round, question) {
  const frame = await socket.next();
  expect(frame.length).toBe(4097);
  expect(frame[0]).toBe(round);
  expect(sameBytes(frame.subarray(1), question)).toBe(true);
}

/** @param {Response} res @param {Uint8Array} bytes */
async function expectAnswer(res, bytes) {
  expect(res.status).toBe(200);
  expect(res.headers.get("Content-Type")).toBe("application/octet-stream");
  expect(sameBytes(new Uint8Array(await res.arrayBuffer()), bytes)).toBe(true);
}

describe("rounds", () => {
  it("passes questions and answers on, unchanged, round by round", async () => {
    const { s, socket } = await connected();
    expect((await answer(s.sid)).status).toBe(204);
    for (const round of [1, 2, 3]) {
      const question = envelope(round);
      expect((await ask(s.sid, question, { round })).status).toBe(202);
      await expectQuestion(socket, round, question);
      expect((await answer(s.sid, { round })).status).toBe(202);
      const reply = envelope(100 + round);
      socket.send(answerFrame(round, reply));
      expect(await socket.next()).toBe(`stored ${round}`);
      // As often as the page likes: an answer may get lost on its way.
      await expectAnswer(await answer(s.sid, { round }), reply);
      await expectAnswer(await answer(s.sid, { round }), reply);
      expect((await answer(s.sid, { round: round + 1 })).status).toBe(204);
    }
    // Only the latest round is kept.
    expect((await answer(s.sid, { round: 1 })).status).toBe(409);
    expect((await answer(s.sid, { round: 5 })).status).toBe(409);
  });

  it("keeps the first question of a round and takes the same one again", async () => {
    const { s, socket } = await connected();
    const question = envelope();
    expect((await ask(s.sid, question)).status).toBe(202);
    await expectQuestion(socket, 1, question);
    expect((await ask(s.sid, question)).status).toBe(202);
    expect((await ask(s.sid, envelope(9))).status).toBe(409);
    socket.send(answerFrame(1, envelope(1)));
    // The next frame is the confirmation: the repeated question did not reach the watch a second time.
    expect(await socket.next()).toBe("stored 1");
    expect((await ask(s.sid, question)).status).toBe(202);
    expect((await ask(s.sid, envelope(9))).status).toBe(409);
    expect((await answer(s.sid)).status).toBe(200);
  });

  it("gives one of two questions at the same time the round", async () => {
    const { s, socket } = await connected();
    const codes = await Promise.all([ask(s.sid, envelope(1)), ask(s.sid, envelope(2)), ask(s.sid, envelope(3))]);
    expect(codes.map((r) => r.status).sort()).toEqual([202, 409, 409]);
    const first = codes.findIndex((r) => r.status === 202);
    expect((/** @type {Uint8Array} */ (await socket.next()))[1]).toBe(first + 1);
  });

  it("refuses a round that is not the next one, or whose predecessor has no answer", async () => {
    const { s, socket } = await connected();
    expect((await ask(s.sid, envelope(), { round: 2 })).status).toBe(409);
    expect((await ask(s.sid, envelope(), { round: 1 })).status).toBe(202);
    expect((await ask(s.sid, envelope(), { round: 2 })).status).toBe(409);
    expect((await answer(s.sid, { round: 2 })).status).toBe(409);
    await socket.next();
    socket.send(answerFrame(1, envelope()));
    await socket.next();
    expect((await ask(s.sid, envelope(), { round: 3 })).status).toBe(409);
    expect((await ask(s.sid, envelope(), { round: 2 })).status).toBe(202);
  });

  it("never gives a question out to a page, and drops it once it is answered", async () => {
    const { s, socket } = await connected();
    await ask(s.sid, envelope());
    const waiting = await answer(s.sid);
    expect(waiting.status).toBe(202);
    expect(await waiting.text()).toBe("");
    await socket.next();
    socket.send(answerFrame(1, envelope()));
    await socket.next();
    expect(Object.keys((await stored(s.sid)).entries).sort()).toEqual(["answer", "meta"]);
    await ask(s.sid, envelope(), { round: 2 });
    expect(Object.keys((await stored(s.sid)).entries).sort()).toEqual(["meta", "question"]);
  });
});

describe("the end", () => {
  it("closes after the last answer, which stays readable", async () => {
    const { s, socket } = await connected();
    const question = envelope();
    await ask(s.sid, question);
    await socket.next();
    const reply = envelope(5);
    socket.send(answerFrame(1, reply, true));
    expect(await socket.next()).toBe("stored 1");
    expect((await socket.closed).code).toBe(1000);
    await expectAnswer(await answer(s.sid), reply);
    expect((await ask(s.sid, question)).status).toBe(202); // a retry of the page
    expect((await ask(s.sid, envelope(), { round: 2 })).status).toBe(410);
    expect((await answer(s.sid, { round: 2 })).status).toBe(409);
    for (const mode of ["create", "resume"]) expect((await watch(s, mode)).res.status).toBe(410);
  });

  it("closes after the last round even if the watch does not say so", async () => {
    const { s, socket } = await connected();
    for (let round = 1; round <= ROUNDS; round++) {
      // Every round from an address of its own: this is about the rounds, not about the limits.
      expect((await ask(s.sid, envelope(), { round })).status).toBe(202);
      await socket.next();
      socket.send(answerFrame(round, envelope()));
      expect(await socket.next()).toBe(`stored ${round}`);
    }
    expect((await socket.closed).code).toBe(1000);
    expect((await answer(s.sid, { round: ROUNDS })).status).toBe(200);
    expect((await ask(s.sid, envelope(), { round: ROUNDS + 1 })).status).toBe(404);
  });

  it("forgets both sides when the watch cancels", async () => {
    const { s, socket } = await connected();
    await ask(s.sid, envelope());
    await socket.next();
    socket.send("cancel");
    expect((await socket.closed).code).toBe(1000);
    expect(Object.keys((await stored(s.sid)).entries)).toEqual(["meta"]);
    expect((await answer(s.sid)).status).toBe(410);
    expect((await ask(s.sid, envelope())).status).toBe(410);
    expect((await watch(s, "resume")).res.status).toBe(410);
  });
});

describe("the watch away and back", () => {
  it("delivers a question that came meanwhile", async () => {
    const { s, socket } = await connected();
    socket.ws.close(1000);
    await socket.closed;
    const question = envelope();
    expect((await ask(s.sid, question)).status).toBe(202);
    const back = (await watch(s, "resume")).socket;
    expect(await back?.next()).toMatch(/^ready \d+ 0$/);
    await expectQuestion(back, 1, question);
  });

  it("asks again for an answer that got lost, and says which one it has", async () => {
    const { s, socket } = await connected();
    const question = envelope();
    await ask(s.sid, question);
    await socket.next();
    const second = (await watch(s, "resume")).socket;
    expect((await socket.closed).code).toBe(4001);
    expect(await second?.next()).toMatch(/^ready \d+ 0$/);
    await expectQuestion(second, 1, question);
    const reply = envelope();
    second?.send(answerFrame(1, reply));
    expect(await second?.next()).toBe("stored 1");
    // Sent twice: confirmed again, and the first one stays.
    second?.send(answerFrame(1, envelope()));
    expect(await second?.next()).toBe("stored 1");
    await expectAnswer(await answer(s.sid), reply);
    const third = (await watch(s, "resume")).socket;
    expect(await third?.next()).toMatch(/^ready \d+ 1$/);
  });

  it("does not extend the session", async () => {
    const { s } = await connected();
    const { expires } = (await stored(s.sid)).entries.meta;
    await watch(s, "resume");
    await watch(s, "create");
    expect((await stored(s.sid)).entries.meta.expires).toBe(expires);
  });
});

describe("the watch socket", () => {
  it("needs the token of the session", async () => {
    const [a, b] = [await newSession(), await newSession()];
    expect((await watch({ ...a, tokenText: b.tokenText })).res.status).toBe(403);
    const none = await call(`/v1/sessions/${a.sid}/watch?mode=create`, { headers: { Upgrade: "websocket" } });
    expect(none.status).toBe(403);
    expect((await watch(a, "create", { Origin: "https://signin.opentodowear.mcdax.de" })).res.status).toBe(403);
    expect((await watch(a, "resume")).res.status).toBe(404);
    expect((await watch(a, "other")).res.status).toBe(400);
    expect(await stored(a.sid)).toEqual({ entries: {}, alarm: null });
  });

  it("closes on anything that is not in the protocol", async () => {
    const wrong = [
      "ack", "", answerFrame(1, envelope()), new Uint8Array(0), new Uint8Array(2),
    ];
    for (const frame of wrong) {
      const { s, socket } = await connected();
      socket.send(frame);
      expect((await socket.closed).code).toBe(4002);
      expect((await answer(s.sid)).status).toBe(204); // the session goes on
    }
    const open = [
      answerFrame(2, envelope()), answerFrame(0, envelope()), answerFrame(1, envelope(1, 4095)),
      answerFrame(1, envelope(1, 4097)), Uint8Array.from(answerFrame(1, envelope()), (b, i) => (i === 1 ? 2 : b)),
    ];
    for (const frame of open) {
      const { s, socket } = await connected();
      await ask(s.sid, envelope());
      await socket.next();
      socket.send(frame);
      expect((await socket.closed).code).toBe(4002);
      expect((await answer(s.sid)).status).toBe(202);
    }
  });
});
