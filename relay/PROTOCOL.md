# Signing in on the phone, protocol version 1

How the watch, the page on the phone and a relay talk to each other. The app
([`Dialogue.kt`](../app/src/main/java/de/mcdax/opentodowear/Dialogue.kt)), the page
([`phone.js`](../app/src/main/assets/signin/phone.js)) and the relay ([`src`](src)) follow this file.

In short: the watch shows a QR code with the address of the page. The part after `#`, which browsers do not send, has a
key in it. With this key the page seals what is typed, and the watch seals what it answers. A relay on the internet
passes both on and can read neither. In the same Wi-Fi it also works without a relay: the watch then serves the page and
takes the messages itself, by the same rules.

## 1. What there is, and who knows it

| Name | Size | Made by | Known to |
|---|---|---|---|
| `key` | 16 random bytes (AES-128) | watch | watch, code, page. **Never** sent to a relay |
| `token` | 32 random bytes | watch | watch; the relay checks it and does not store it |
| `sid` | 16 bytes: the first 16 of `SHA-256("opentodowear-signin-sid-v1" ‖ token)` | watch | watch, code, page, relay. In the Wi-Fi: the text `local` |
| `phone` | 16 random bytes | page | page, watch |

As text, all of them are base64url without padding: 22 characters for 16 bytes, 43 for 32. The relay accepts the
canonical form only (unused bits are zero).

Every code has a new `key`, `token` and `sid`. A code and everything that follows from it works for **600 seconds**;
nothing extends that.

## 2. The code

```
https://signin.opentodowear.mcdax.de/#<relay id><sid><key>[u][.<language>]     over the internet
http://<watch>:<port>/#<key>[u][.<language>]                                   in the same Wi-Fi
```

- Relay id: one letter, a fixed address in the app and in the page. `a` is `https://relay01.opentodowear.mcdax.de`, `b`
  is `https://relay02.opentodowear.mcdax.de`. A code with `b` opens the page at `https://signin2.opentodowear.mcdax.de/`,
  so that it does not need the host of `a`. The address of an id never changes; a relay that moves gets a new id. The
  page never takes an address out of the code.
- `key`: its last character has four bits to spare. The app sets the lowest of them (`A`, `Q`, `g`, `w` become `B`, `R`,
  `h`, `x`) to say that it knows the questions `ways`, `browser` and `wait` of section 4; apps up to 0.5.0 leave them
  zero, and the page then asks for everything at once as they expect. Whoever decodes the key drops these bits, so an
  older page works with such a code, too.
- `u`: the watch is signed in and only asks for the passphrase of an encrypted account.
- Language: two or three lower-case letters, left out for English.

The page removes the fragment from the address bar.

## 3. Envelopes

Every message has exactly **4096 bytes**, so that its length says nothing:

```
nonce (12) | AES-128-GCM( length (2, big-endian) | JSON (UTF-8) | zeros ) | tag (16)
additional data: "opentodowear-signin/v1|<sid>|<kind>|<round>"     kind: q (question) or a (answer), round: 1 to 12
```

The nonce is random for every envelope. Thanks to the additional data, a message cannot be passed off as one of another
round, another conversation or the other side.
[`signin-vectors.json`](../app/src/test/resources/signin-vectors.json) has examples that the app and the page are tested
with.

## 4. The conversation

It consists of rounds, **12** at most. In every round the page asks once and the watch answers once. A question:

```json
{"phone": "…", "server": "…", "email": "…", "password": "…", "token": "…", "code": "…", "passphrase": "…", "skip": true,
 "ways": true, "browser": true, "wait": true}
```

Everything but `phone` may be missing. `phone` is the same in all rounds. `token` is an API token instead of e-mail
address and password, `code` the second factor, `skip` leaves the passphrase for later.

The page cannot ask a server itself, as servers do not allow other origins; the watch does it:

- `ways`: how one can sign in to `server`; without `server`, to the one asked about before, which is how a page that was
  loaded anew finds its way back.
- `browser`: start signing in on the server's own page, if the watch has not done so by itself.
- `wait`: tell me how the sign-in on the server's page ends. The watch answers as soon as it knows, or with `browser`
  again after a while: 20 seconds the first time and 20 more every time, so that the rounds last as long as the code.

A question without any of the three chooses another way and ends a sign-in on the server's page that is still open.

The answer is `{"state": "…", "message": "…"}`, for `browser` and `account` with more fields:

| State | Meaning | |
|---|---|---|
| `server` | The watch does not know which server; ask for it | goes on |
| `account` | Ask for e-mail address and password, or an API token | goes on |
| `browser` | The sign-in on the server's page is open | goes on |
| `code` | The server asks for the second factor | goes on |
| `passphrase` | Signed in; the account is encrypted | goes on |
| `error` | It did not work, `message` says why | goes on |
| `done` | Signed in or unlocked | the end |
| `watch` | A question is left that only the watch can ask | the end |
| `denied` | "Don't sign in" was chosen on the watch | the end |
| `taken` | The conversation belongs to another phone | the end |
| `refused` | Refused on the server's page | the end |
| `expired` | Nobody approved it in time | the end |
| `limited` | Approved for less than the app needs; signed out again | the end |
| `failed` | The sign-in on the server's page did not work, `message` says why | the end |

| Field | Meaning |
|---|---|
| `server` | The server as the watch shows it |
| `browser`, `password` | Whether the server has a page for it, and whether it takes passwords |
| `sso` | What the server's single sign-on is called; missing if it has none |
| `url`, `code` | With `browser`: the server's page for this sign-in, and the code that this page and the watch show. The page opens only `https://` and `http://` addresses |

The answer of round 12 is the end whatever it says.

Rules for the watch:

- The first question decides which `phone` the conversation belongs to. A question with another one gets `taken`, and
  the conversation is over.
- The same bytes for the same round are the same question: it is answered with the same envelope and never acted on
  twice.
- An envelope that does not open is not from somebody who has seen the code. It is not answered. With a relay, the watch
  cancels the session, since the round is used up.
- Before the watch sends an e-mail address, a password or a token to a server it asks on its own display whether to sign
  in as this account on this server, once for each account of a conversation. The code may have been photographed by
  somebody else. An API token does not say whose it is; the watch then asks with the address of the server only, and
  before the token is sent.
- With a sign-in on the server's page, whose account it is shows only at the end. The watch uses the access for
  one thing first, to ask whose it is; then it asks on its display, and only a yes signs it in. After a no it ends the
  access at the server.
- While such a sign-in is open the watch shows its code. It goes on without the phone: the page is in the background
  then, and may not come back.

## 5. The relay: for the page

All requests need an `Origin` out of the relay's `PAGE_ORIGINS`, otherwise `403`. Answers have CORS headers for this
origin.

`POST /v1/sessions/<sid>/rounds/<n>` with `Content-Type: application/octet-stream` and one envelope asks:

| Status | Meaning |
|---|---|
| 202 | Stored, or the same bytes as before |
| 409 | This round has another question, or it is not this round's turn |
| 404 | No such session, or it has expired |
| 410 | The conversation is over |
| 400, 408, 413, 415 | Not 4096 bytes, too slow (10 s), too large, wrong type |
| 429 | Too many requests, see section 8 |

`GET /v1/sessions/<sid>/rounds/<n>` looks for the answer:

| Status | Meaning |
|---|---|
| 200 | The envelope with the answer. It can be fetched again until the next question or the expiry |
| 202 | Asked, not answered yet |
| 204 | Nobody has asked in this round, and it is its turn |
| 409 | Another round's turn |
| 404 | No such session, or it has expired |
| 410 | Cancelled by the watch |

A round begins once the one before is answered. Questions are never given out here. The page asks for the answer once a
second, and not while it is hidden.

## 6. The relay: for the watch

`GET /v1/sessions/<sid>/watch?mode=create|resume` opens a WebSocket. It needs `Authorization: Bearer <token>` with the
token the `sid` was made from (otherwise `403`), and no `Origin`: browsers cannot use it. `create` makes the session if
there is none, `resume` does not (`404`). A session that is over gives `410`.

| Direction | Message | Meaning |
|---|---|---|
| relay → watch | text `ready <seconds> <round>` | First message: the time left, and the last round whose answer is stored (0: none) |
| relay → watch | binary: round (1 byte) and envelope | The open question; sent again after every new connection until it is answered |
| relay → watch | text `stored <round>` | The answer is stored |
| watch → relay | binary: round (1 byte), `1` for the last answer or `0` (1 byte), envelope | The answer |
| watch → relay | text `cancel` | The code is no longer valid |

Close codes: `1000` over, `4000` expired, `4001` replaced by a newer connection of the watch, `4002` message not
understood.

After the last answer the relay keeps this one answer until the session expires, so that a page that lost its connection
still gets it.

The watch closes the connection while its display is off and nobody waits for an answer, and opens it again with
`resume`. It does not follow redirects.

`GET /v1/health` answers `ok`, `GET /v1/version` the commit the relay was made from, if it knows it.

## 7. In the same Wi-Fi

The watch listens on its address in the Wi-Fi, on a free port, while the code is valid and the conversation runs. It
serves the files of the page and the two requests of section 5 for the session `local`, with one more status:
`403` for an envelope that does not open (the round stays free).

There is no TLS: the QR code would have to bring a certificate along that browsers accept. Section 9 says what that
means.

## 8. Rate limits

Per client address (IPv6: per /64) and minute: 12 connections of a watch, 12 questions, 120 looks for an answer. More
gives `429` with `Retry-After: 60` and `X-Relay-Limit: 1`, by which the check after a deploy knows the relay's own limit. A self-hosted relay leaves this to the proxy in front of it
([`selfhost/README.md`](selfhost/README.md)).

## 9. What this protects against

- **The operator of a relay, or somebody who breaks into it**, sees client addresses, times and the number of rounds. They
  cannot read or change a message.
- **Messages that are kept.** A relay deletes a session after 600 seconds and gives nothing out after that. At Cloudflare
  the sealed messages are on a disk until then, and Cloudflare can restore deleted ones for up to 30 days
  ([point-in-time recovery](https://developers.cloudflare.com/durable-objects/api/sqlite-storage-api/)). The self-hosted
  relay keeps them in memory only. Without the code nobody can read them, so a code should not be kept either.
- **Somebody who knows only the `sid`** can use up a round with rubbish. That ends the conversation and nothing else.
- **Somebody who sees the code** (over a shoulder, in a photo) can take part instead of the phone. They cannot read
  what the phone has already sent, unless they can also get hold of the messages. What they can do is offer the watch
  an account of their own; hence the question on the watch. They can also make the watch ask an address of their choice,
  without any data of the user, whether an OpenTodo server is there; plain `http://` only in private networks.
- **A page of the server that somebody else has opened**: its code is compared with the one on the watch, which is why the
  watch shows it all the time.
- **Whoever serves the page** could serve another one and read what is typed. Over the internet this is the host of the
  page; `signin-page/verify.sh` compares what it serves with this repository. In the Wi-Fi it is the watch, but somebody
  who can change the traffic in that Wi-Fi can replace the page, because there is no TLS.
