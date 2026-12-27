// Routing, method checks, common headers, CORS and the origin rule.
import { env } from "cloudflare:workers";
import { describe, expect, it } from "vitest";
import worker from "../src/index.js";
import { sidForToken } from "../src/protocol.js";
import { ORIGIN, answer, ask, call, envelope, newSession, watch } from "./helpers.js";

/** @param {Response} res */
function expectCommonHeaders(res) {
  expect(res.headers.get("Cache-Control")).toBe("no-store");
  expect(res.headers.get("X-Content-Type-Options")).toBe("nosniff");
}

/** @param {Response} res */
function expectCors(res, origin = ORIGIN) {
  expect(res.headers.get("Access-Control-Allow-Origin")).toBe(origin);
  expect(res.headers.get("Vary")).toContain("Origin");
  expect(res.headers.get("Access-Control-Expose-Headers")).toBe("Retry-After");
}

/** @param {Response} res */
function expectNoCors(res) {
  expect(res.headers.get("Access-Control-Allow-Origin")).toBeNull();
}

describe("routing", () => {
  it("makes the same session id from a token as the watch", async () => {
    // Also in DialogueTest.kt of the app.
    expect(await sidForToken(Uint8Array.from({ length: 32 }, (_, i) => i))).toBe("u4hJ0zeMg-kae25YVnyqPg");
  });

  it("says which commit it is", async () => {
    const version = (/** @type {object} */ extra, init = {}) =>
      worker.fetch(new Request("https://relay.example/v1/version", init), /** @type {any} */ ({ ...env, ...extra }));
    const res = await version({ REVISION: "0123abc" });
    expect([res.status, await res.text()]).toEqual([200, "0123abc"]);
    expectCommonHeaders(res);
    expect(await (await version({ REVISION: undefined })).text()).toBe("");
    expect((await version({}, { method: "POST" })).status).toBe(405);
  });

  it("answers health with ok", async () => {
    const res = await call("/v1/health");
    expect(res.status).toBe(200);
    expect(await res.text()).toBe("ok");
    expectCommonHeaders(res);
    // HEAD as well (uptime monitors use it), without a body.
    const head = await call("/v1/health", { method: "HEAD" });
    expect(head.status).toBe(200);
    expect(await head.text()).toBe("");
    expectCommonHeaders(head);
  });

  it("answers unknown paths with 404", async () => {
    for (const path of ["/", "/v1", "/v2/health", "/v1/sessions", "/v1/sessions/", "/v1/sessions/x/rounds", "/v1/sessions/x/y/z", "/favicon.ico"]) {
      const res = await call(path);
      expect(res.status, path).toBe(404);
      expectCommonHeaders(res);
    }
  });

  it("answers a bad or non-canonical sid with 404 without touching an object", async () => {
    const { sid } = await newSession();
    const last = sid.at(-1);
    // The last of 22 characters carries 4 unused bits; flipping the lowest one keeps the bytes, so it is the
    // same session spelled differently and must be refused.
    const nonCanonical = sid.slice(0, -1) + "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"[
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".indexOf(last) ^ 1];
    const failing = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };
    for (const bad of [sid.slice(1), sid + "A", sid.slice(0, -1) + "=", sid.slice(0, -1) + "+", nonCanonical, "%2e%2e"]) {
      for (const path of [`/v1/sessions/${bad}/rounds/1`, `/v1/sessions/${bad}/rounds/12`]) {
        const res = await worker.fetch(
          new Request(`https://relay.test${path}`, { headers: { Origin: ORIGIN } }),
          { SESSIONS: /** @type {any} */ (failing), PAGE_ORIGINS: env.PAGE_ORIGINS },
        );
        expect(res.status, path).toBe(404);
        expectCommonHeaders(res);
      }
    }
  });

  it("answers a round that does not exist with 404", async () => {
    const s = await newSession();
    await (await watch(s)).socket?.next();
    for (const round of ["0", "01", "13", "99", "1a", "-1", "", "1/"]) {
      expect((await answer(s.sid, { round })).status, round).toBe(404);
      expect((await ask(s.sid, envelope(), { round })).status, round).toBe(404);
    }
  });

  it("answers a wrong method on a known path with 405", async () => {
    const { sid } = await newSession();
    const cases = [
      ["/v1/health", "POST"],
      [`/v1/sessions/${sid}/rounds/1`, "DELETE"],
      [`/v1/sessions/${sid}/rounds/1`, "PUT"],
      [`/v1/sessions/${sid}/watch`, "POST"],
    ];
    for (const [path, method] of cases) {
      const res = await call(path, { method, headers: { Origin: ORIGIN } });
      expect(res.status, `${method} ${path}`).toBe(405);
      expect(res.headers.get("Allow")).toBeTruthy();
      expectCommonHeaders(res);
    }
  });

  it("answers with 503, CORS and an empty body when something fails inside", async () => {
    const { sid } = await newSession();
    const broken = { idFromName() { throw new Error("internal detail"); }, get() { throw new Error("x"); } };
    const res = await worker.fetch(
      new Request(`https://relay.test/v1/sessions/${sid}/rounds/1`, { headers: { Origin: ORIGIN } }),
      { SESSIONS: /** @type {any} */ (broken), PAGE_ORIGINS: env.PAGE_ORIGINS },
    );
    expect(res.status).toBe(503);
    expect(await res.text()).toBe("");
    expectCors(res);
    expectCommonHeaders(res);
  });
});

describe("CORS and origins", () => {
  it("answers a preflight without an object", async () => {
    const { sid } = await newSession();
    const failing = { idFromName() { throw new Error("object touched"); }, get() { throw new Error("object touched"); } };
    for (const path of [`/v1/sessions/${sid}/rounds/1`, `/v1/sessions/${sid}/rounds/2`]) {
      const res = await worker.fetch(
        new Request(`https://relay.test${path}`, {
          method: "OPTIONS",
          headers: { Origin: ORIGIN, "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "content-type" },
        }),
        { SESSIONS: /** @type {any} */ (failing), PAGE_ORIGINS: env.PAGE_ORIGINS },
      );
      expect(res.status).toBe(204);
      expectCors(res);
      expect(res.headers.get("Access-Control-Allow-Methods")).toBe("GET, POST");
      expect(res.headers.get("Access-Control-Allow-Headers")).toBe("Content-Type");
      expect(res.headers.get("Access-Control-Max-Age")).toBe("86400");
      expectCommonHeaders(res);
    }
  });

  it("refuses a preflight from a foreign origin", async () => {
    const { sid } = await newSession();
    const res = await call(`/v1/sessions/${sid}/rounds/1`, { method: "OPTIONS", headers: { Origin: "https://evil.example" } });
    expect(res.status).toBe(403);
    expectNoCors(res);
  });

  it("puts CORS headers on every answer to an allowed origin, rejections included", async () => {
    const s = await newSession();
    // 404: no such session
    expectCors(await answer(s.sid));
    const notFound = await ask(s.sid, envelope());
    expect(notFound.status).toBe(404);
    expectCors(notFound);
    // 400 empty body, 413 too large, 415 wrong type
    const { socket } = await watch(s);
    await socket?.next();
    const empty = await ask(s.sid, new Uint8Array(0));
    expect(empty.status).toBe(400);
    expectCors(empty);
    expect((await ask(s.sid, new Uint8Array(4095))).status).toBe(400);
    const large = await ask(s.sid, new Uint8Array(4097));
    expect(large.status).toBe(413);
    expectCors(large);
    const type = await ask(s.sid, envelope(), { type: "text/plain" });
    expect(type.status).toBe(415);
    expectCors(type);
    // 409 another question for the same round
    expect((await ask(s.sid, envelope(1))).status).toBe(202);
    const conflict = await ask(s.sid, envelope(2));
    expect(conflict.status).toBe(409);
    expectCors(conflict);
    // 410 cancelled
    const t = await newSession();
    const second = await watch(t);
    await second.socket?.next();
    second.socket?.send("cancel");
    await second.socket?.closed;
    const gone = await ask(t.sid, envelope());
    expect(gone.status).toBe(410);
    expectCors(gone);
    // 405
    const method = await call(`/v1/sessions/${s.sid}/rounds/1`, { method: "PUT", headers: { Origin: ORIGIN } });
    expect(method.status).toBe(405);
    expectCors(method);
  });

  it("puts CORS headers and Retry-After on 429", async () => {
    const { sid } = await newSession();
    const refuse = { limit: async () => ({ success: false }) };
    const environment = { SESSIONS: env.SESSIONS, PAGE_ORIGINS: env.PAGE_ORIGINS, LIMIT_ASK: refuse, LIMIT_ANSWER: refuse };
    for (const request of [
      new Request(`https://relay.test/v1/sessions/${sid}/rounds/1`, {
        method: "POST", body: envelope(), headers: { Origin: ORIGIN, "Content-Type": "application/octet-stream" },
      }),
      new Request(`https://relay.test/v1/sessions/${sid}/rounds/1`, { headers: { Origin: ORIGIN } }),
    ]) {
      const res = await worker.fetch(request, /** @type {any} */ (environment));
      expect(res.status).toBe(429);
      expect(res.headers.get("Retry-After")).toBe("60");
      expect(res.headers.get("X-Relay-Limit")).toBe("1");
      expectCors(res);
    }
  });

  it("refuses a missing or foreign Origin when asking and when reading an answer", async () => {
    const s = await newSession();
    const { socket } = await watch(s);
    await socket?.next();
    const foreign = [
      null,
      "https://evil.example",
      "http://signin.opentodowear.mcdax.de",
      "https://signin.opentodowear.mcdax.de:443",
      "https://signin.opentodowear.mcdax.de.evil.example",
      // A host below the page's: an old or preview copy of the page must not reach this relay.
      "https://0123abcd.signin.opentodowear.mcdax.de",
      "https://main.signin.opentodowear.mcdax.de",
      "null",
    ];
    for (const origin of foreign) {
      const p = await ask(s.sid, envelope(), { origin });
      expect(p.status, `POST ${origin}`).toBe(403);
      expectNoCors(p);
      const g = await answer(s.sid, { origin });
      expect(g.status, `GET ${origin}`).toBe(403);
      expectNoCors(g);
    }
    // Nothing was stored by the refused POSTs.
    expect((await answer(s.sid)).status).toBe(204);
  });

  it("never puts CORS headers on the watch route", async () => {
    const s = await newSession();
    const res = await call(`/v1/sessions/${s.sid}/watch?mode=create`, { headers: { Origin: ORIGIN } });
    expect(res.status).toBe(426);
    expectNoCors(res);
  });
});
