// @ts-check
// Front Worker of the sign-in relay: routing, validation, CORS, rate limits, the token check and reading the POST
// body. Everything that needs state is passed to the session's Durable Object (session.js) in a new internal
// request that carries only what the object needs; the token is checked here and never passed on. Nothing is
// logged.
import {
  BODY_TIMEOUT_MS,
  ENVELOPE_BYTES,
  RETRY_AFTER_SECONDS,
  bearerToken,
  isCanonicalSid,
  pageOrigins,
  readCapped,
  roundNumber,
  sidForToken,
} from "./protocol.js";

export { SignInSession } from "./session.js";

/**
 * @typedef {{ limit(options: { key: string }): Promise<{ success: boolean }> }} RateLimit
 * @typedef {{
 *   SESSIONS: DurableObjectNamespace,
 *   PAGE_ORIGINS?: string,
 *   REQUIRE_LIMITS?: string,
 *   REVISION?: string,
 *   LIMIT_WATCH?: RateLimit,
 *   LIMIT_ASK?: RateLimit,
 *   LIMIT_ANSWER?: RateLimit,
 * }} Env
 */

const SESSION_PATH = /^\/v1\/sessions\/([^/]*)\/(watch|rounds\/([^/]*))$/;
const INTERNAL = "https://session";

/**
 * Whether a request may go on. A failing limiter means "allowed": the per-session limits in the object still hold,
 * and the relay should not go down with its limiter. A missing binding means "allowed" too (self-hosted relay,
 * tests), unless the relay requires its limits (`REQUIRE_LIMITS` is "1"): then it is a deploy error, and the
 * request fails with 503.
 * @param {RateLimit | undefined} binding
 * @param {string} key
 * @param {boolean} [required]
 */
export async function allowed(binding, key, required = false) {
  if (!binding) {
    if (required) throw new Error("rate limit binding missing");
    return true;
  }
  try {
    const { success } = await binding.limit({ key });
    return success;
  } catch {
    return true;
  }
}

/**
 * The rate-limit key of a client address: an IPv4 address as it is, an IPv6 address cut to its /64 (one client
 * usually holds a whole /64 and could otherwise rotate through it), an IPv4-mapped IPv6 address as IPv4. Anything
 * that does not parse is used as it is.
 * @param {string} ip
 */
export function limitKey(ip) {
  if (!ip.includes(":")) return ip;
  const groups = ipv6Groups(ip);
  if (!groups) return ip;
  if (groups.slice(0, 5).every((g) => g === 0) && groups[5] === 0xffff) {
    return [groups[6] >> 8, groups[6] & 255, groups[7] >> 8, groups[7] & 255].join(".");
  }
  return `${groups.slice(0, 4).map((g) => g.toString(16)).join(":")}::/64`;
}

/**
 * The eight 16-bit groups of an IPv6 address in text form (with `::` and a trailing IPv4 part), or null.
 * @param {string} text
 * @returns {number[] | null}
 */
function ipv6Groups(text) {
  const halves = text.split("::");
  if (halves.length > 2) return null;
  /** @param {string} part */
  const parse = (part) => {
    /** @type {number[]} */
    const out = [];
    if (part === "") return out;
    const pieces = part.split(":");
    for (const [i, piece] of pieces.entries()) {
      const v4 = i === pieces.length - 1 ? /^(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})$/.exec(piece) : null;
      if (v4) {
        const b = v4.slice(1).map(Number);
        if (b.some((n) => n > 255)) return null;
        out.push((b[0] << 8) | b[1], (b[2] << 8) | b[3]);
      } else if (/^[0-9a-fA-F]{1,4}$/.test(piece)) {
        out.push(parseInt(piece, 16));
      } else {
        return null;
      }
    }
    return out;
  };
  const head = parse(halves[0]);
  const tail = halves.length === 2 ? parse(halves[1]) : [];
  if (!head || !tail) return null;
  if (halves.length === 1) return head.length === 8 ? head : null;
  const missing = 8 - head.length - tail.length;
  return missing >= 1 ? [...head, ...new Array(missing).fill(0), ...tail] : null;
}

/**
 * @param {number} status
 * @param {HeadersInit} [headers]
 */
function plain(status, headers) {
  return new Response(null, { status, headers });
}

/**
 * Adds the headers every answer carries, and the CORS headers for an allowed page origin.
 * @param {Response} response
 * @param {string | null} corsOrigin
 */
function finish(response, corsOrigin) {
  const out = new Response(response.body, response);
  out.headers.set("Cache-Control", "no-store");
  out.headers.set("X-Content-Type-Options", "nosniff");
  if (corsOrigin) {
    out.headers.set("Access-Control-Allow-Origin", corsOrigin);
    out.headers.append("Vary", "Origin");
    out.headers.set("Access-Control-Expose-Headers", "Retry-After");
  }
  return out;
}

/** The second header tells this limit from one of anything in front of the relay; the check after a deploy looks for it. */
function tooMany() {
  return plain(429, { "Retry-After": String(RETRY_AFTER_SECONDS), "X-Relay-Limit": "1" });
}

/**
 * @param {Env} env
 * @param {string} sid
 */
function session(env, sid) {
  return env.SESSIONS.get(env.SESSIONS.idFromName(sid));
}

export default {
  /**
   * @param {Request} request
   * @param {Env} env
   * @returns {Promise<Response>}
   */
  async fetch(request, env) {
    const url = new URL(request.url);
    const origin = request.headers.get("Origin");
    const match = SESSION_PATH.exec(url.pathname);
    const pageRoute = match !== null && match[2] !== "watch";
    const corsOrigin = pageRoute && origin !== null && pageOrigins(env.PAGE_ORIGINS).has(origin) ? origin : null;
    try {
      const response = await route(request, env, url, match, origin, corsOrigin);
      // A 101 carries the WebSocket; a new Response would lose it, so it is passed on exactly as it came.
      return response.status === 101 ? response : finish(response, corsOrigin);
    } catch {
      return finish(plain(503), corsOrigin);
    }
  },
};

/**
 * @param {Request} request
 * @param {Env} env
 * @param {URL} url
 * @param {RegExpExecArray | null} match
 * @param {string | null} origin
 * @param {string | null} corsOrigin
 * @returns {Promise<Response>}
 */
async function route(request, env, url, match, origin, corsOrigin) {
  if (url.pathname === "/v1/health") {
    if (request.method === "HEAD") return plain(200);
    return request.method === "GET" ? new Response("ok") : plain(405, { Allow: "GET, HEAD" });
  }
  // The commit the relay was made from, set at the deploy.
  if (url.pathname === "/v1/version") {
    return request.method === "GET" ? new Response(env.REVISION ?? "") : plain(405, { Allow: "GET" });
  }
  if (!match) return plain(404);
  const [, sid, kind] = match;
  const round = kind === "watch" ? null : roundNumber(match[3]);
  const ip = limitKey(request.headers.get("CF-Connecting-IP") ?? "unknown");
  const required = env.REQUIRE_LIMITS === "1";

  if (kind !== "watch" && request.method === "OPTIONS") {
    if (!corsOrigin) return plain(403);
    return plain(204, {
      "Access-Control-Allow-Methods": "GET, POST",
      "Access-Control-Allow-Headers": "Content-Type",
      "Access-Control-Max-Age": "86400",
    });
  }
  if (!isCanonicalSid(sid)) return plain(404);
  if (kind !== "watch" && round === null) return plain(404);

  if (kind === "watch") {
    if (request.method !== "GET") return plain(405, { Allow: "GET" });
    const mode = url.searchParams.get("mode");
    if (mode !== "create" && mode !== "resume") return plain(400);
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return plain(426, { Upgrade: "websocket" });
    }
    // Browsers always send Origin on a WebSocket; the watch never does.
    if (origin !== null) return plain(403);
    const token = bearerToken(request.headers.get("Authorization"));
    if (!token || (await sidForToken(token)) !== sid) return plain(403);
    if (!(await allowed(env.LIMIT_WATCH, ip, required))) return tooMany();
    return session(env, sid).fetch(
      new Request(`${INTERNAL}/watch?mode=${mode}`, { headers: { Upgrade: "websocket" } }),
    );
  }

  if (request.method === "POST") {
    if (!corsOrigin) return plain(403);
    const type = (request.headers.get("Content-Type") ?? "").split(";")[0].trim().toLowerCase();
    if (type !== "application/octet-stream") return plain(415);
    const length = request.headers.get("Content-Length");
    if (length !== null && !(Number(length) <= ENVELOPE_BYTES)) return plain(413);
    if (!(await allowed(env.LIMIT_ASK, ip, required))) return tooMany();
    // The whole body is read here, with the cap and a deadline, before the session object is involved: a slow or
    // stalled upload then holds only this request, never an object (objects are billed while they are active).
    const body = await readCapped(request.body, ENVELOPE_BYTES, BODY_TIMEOUT_MS);
    if (body === "too large") return plain(413);
    if (body === "too slow") return plain(408);
    if (body.length !== ENVELOPE_BYTES) return plain(400);
    return session(env, sid).fetch(new Request(`${INTERNAL}/${round}`, { method: "POST", body }));
  }

  if (request.method !== "GET") return plain(405, { Allow: "GET, POST, OPTIONS" });
  if (!corsOrigin) return plain(403);
  if (!(await allowed(env.LIMIT_ANSWER, ip, required))) return tooMany();
  return session(env, sid).fetch(new Request(`${INTERNAL}/${round}`));
}
