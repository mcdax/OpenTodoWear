# The page of "Sign in on phone"

The code on the watch opens this page on the phone. It asks for the account and hands it to the watch, sealed with a key
that only the code has; [`relay/PROTOCOL.md`](../relay/PROTOCOL.md) says how. The page itself is part of the app,
[`app/src/main/assets/signin`](../app/src/main/assets/signin): on the same Wi-Fi the watch serves it, over the internet it
comes from `https://signin.opentodowear.mcdax.de` (Cloudflare) or `https://signin2.opentodowear.mcdax.de` (the maintainer's
server), depending on the relay. All of them are the same files. This directory has what builds, tests and
hosts them.

| File | Purpose |
|---|---|
| `build.mjs` | Makes `gcm.js` from [@noble/ciphers](https://github.com/paulmillr/noble-ciphers): browsers have no AES on pages without https, such as the watch's |
| `test/phone.test.mjs` | The conversation with the watch, without a page |
| `test/page.test.mjs` | The page in Chromium |
| `test/vectors.mjs` | Makes the test vectors that this page and the app both have to understand |
| `_headers` | The headers, on every host |
| `Dockerfile`, `nginx.conf` | The page as a container |
| `wrangler.jsonc`, `deploy.sh` | The page at Cloudflare; see [`relay/README.md`](../relay/README.md#deploy) |
| `test/container.sh`, `verify.sh` | Compares what a host serves with a commit, byte for byte |

```sh
npm ci --ignore-scripts
npm test          # needs Chrome or Chromium; CHROME=<path> if it is somewhere unusual, PICTURES=<dir> for pictures
npm run build     # after changing the version of @noble/ciphers
```

## Hosting

The container serves files and nothing else, without an access log. It needs no write access:

```yaml
services:
  signin-page:
    build:
      context: https://github.com/mcdax/OpenTodoWear.git#<commit>
      dockerfile: signin-page/Dockerfile
      args: { COMMIT: <commit> }
    restart: unless-stopped
    read_only: true
    tmpfs: ["/tmp:size=8m,mode=1777"]
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    mem_limit: 64m
```

It listens on port 8080 (plain HTTP); a proxy in front of it terminates TLS and must not change the page. Whoever
controls this host could replace the page and read what is typed, so check it after every update, and any time:
`signin-page/verify.sh`.

Another address for a page or a relay has to be in `RELAYS` (`Dialogue.kt`, for relays `phone.js` too), in the relays'
`PAGE_ORIGINS` and in `_headers`. A test compares them.
