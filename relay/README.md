# Relay for signing in on the phone

Passes sealed questions and answers between the page on the phone and the watch, so that "Sign in on phone" works on any
network. It never has the key and cannot read them. It keeps one question and one answer per session, for ten minutes at
most, and logs nothing. [PROTOCOL.md](PROTOCOL.md) describes what is sent, and in section 9 what Cloudflare can restore.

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

## Addresses

| Id in the code | Relay | Page | Runs on |
|---|---|---|---|
| `a` | `relay01.opentodowear.mcdax.de` | `signin.opentodowear.mcdax.de` | Cloudflare |
| `b` | `relay02.opentodowear.mcdax.de` | `signin2.opentodowear.mcdax.de` | the maintainer's server (`selfhost/`) |

The app tries the relays in `RELAYS` (`Dialogue.kt`) in order and takes the page that belongs to the one that answers. An id always stands for the same address: a relay that
moves gets a new one, in the app, in `phone.js` and in `signin-page/_headers`. The names in `wrangler.jsonc` are what is
deployed; do not override them on the command line, the next deploy would put them back.

`PAGE_ORIGINS` lists the origins that may ask. Never add previews or copies of the page.

## Deploy

Actions → **Deploy the phone sign-in** → Run workflow, on `main`. It tests the commit, waits for the maintainer's approval,
deploys the relay and the page to Cloudflare and checks both from outside. Relays and pages on other hosts are not part of
it; build their images from the same commit.

Once, before the first deploy: an API token of the Cloudflare account with the zone `mcdax.de` (Workers · Admin, later
Editor is enough; Account Settings · Read; Workers Routes · Edit for this zone; User Details and Memberships · Read) goes into the GitHub environment
`production` as `CLOUDFLARE_API_TOKEN`, next to `CLOUDFLARE_ACCOUNT_ID`. The environment allows only `main` and requires
the maintainer as reviewer. The first deploy creates the DNS records; a `CNAME` of the same name would make it fail.

To go back: `npx wrangler deployments list` and `npx wrangler rollback <version id>` in `relay/`.
