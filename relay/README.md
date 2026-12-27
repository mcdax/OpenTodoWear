# Relay for signing in on the phone

Passes sealed questions and answers between the page on the phone and the watch, so that "Sign in on phone" works on any
network. It never has the key and cannot read them. It keeps one question and one answer per session, for ten minutes at
most, and logs nothing. [PROTOCOL.md](PROTOCOL.md) describes what is sent.

It is a Cloudflare Worker with one Durable Object per session, and runs without Cloudflare as well:
[selfhost/README.md](selfhost/README.md).

| File | Purpose |
|---|---|
| `src/index.js` | Routes, checks, CORS, rate limits. Reads the whole question before the session is involved |
| `src/session.js` | Durable Object `SignInSession`: the rounds, the connection of the watch, the expiry |
| `src/protocol.js` | Constants and small helpers |
| `wrangler.jsonc` | Configuration for Cloudflare: name, address, limits, allowed origins |
| `selfhost/` | The same code as a container |
| `test/` | Tests; they run in `workerd`, the runtime of Cloudflare Workers |

```sh
npm ci
npm test
npx wrangler deploy --dry-run    # checks the configuration, uploads nothing
```

A run may print `Network connection lost` for the tests that stop reading a body that is too large. That is not a
failure.

## Addresses

| Id in the code | Address | Runs on |
|---|---|---|
| `a` | `relay01.opentodowear.mcdax.de` | Cloudflare; not in use yet |
| `b` | `relay02.opentodowear.mcdax.de` | the maintainer's server (`selfhost/`) |

The app tries the relays in `RELAYS` (`Dialogue.kt`) in order. An id always stands for the same address: a relay that
moves gets a new one, in the app, in `phone.js` and in `signin-page/_headers`. The names in `wrangler.jsonc` are what is
deployed; do not override them on the command line, the next deploy would put them back.

`PAGE_ORIGINS` lists the origins that may ask. Never add previews or copies of the page.
