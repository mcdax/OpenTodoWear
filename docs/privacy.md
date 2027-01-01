---
title: OpenTodo Wear – Privacy policy
---

# Privacy policy

OpenTodo Wear ("the app", also written OpenTodoWear, and "OpenTodo" on the watch) is an unofficial Wear OS app for the
tasks on your OpenTodo server. This policy describes what happens with your data. Last updated: 28 December 2026.

## Summary

The developer of the app does not collect any of your data and cannot read any of it. The app has no analytics, no
advertising, no crash reporting and no tracking. It connects only to the server you enter and, only while you sign in
on your phone, to a relay that passes on what it cannot read.

## What the app stores on your watch

- Your tasks, reminders, projects, labels and filters, the comments you last read, changes not yet sent, and the
  settings of the app.
- The address of your server, your e-mail address or name, and an access token, with the one that renews it if you signed
  in on your server's page. Tokens are encrypted with a key from the Android Keystore; the rest is in the app's private storage, which other apps cannot read. Your password is never
  stored.
- If your account uses end-to-end encryption: the key of your account, encrypted with a key from the Android Keystore.
  Your passphrase is never stored. The decrypted tasks are in the app's private storage like those of other accounts.

Reminders and the focus timer show the name of the task in a notification on the watch. You can turn the names off under
**Settings → Times and reminders**; an account that is locked shows none.

This data stays on the watch. It is excluded from Android backups. Signing out deletes all of it except the
app's settings and revokes the token on the server if it can be reached. An API token that you entered yourself is not
revoked: you manage it on your server. Uninstalling the app deletes everything on the watch.

If a sign-in ends after your server has given out a token but before the app uses it, the app revokes that token. Until
that has worked, it stays on the watch, encrypted, with the address of the server, and the app contacts that server again
later to revoke it, also after signing out.

## What the app sends, and to whom

The app connects to the OpenTodo server that you enter. Only when you sign in, it sends your e-mail address, password
and, if used, two-factor code, or an API token instead. If you sign in on your server's page, for example with single
sign-on, the app never sees your password: it sends the server the model name of your watch and gets its access from it once
you have approved that. After that it sends its access token with every request, and your
changes, including focus sessions and the time logged with them. How that server handles your data is up to its operator.

With end-to-end encryption, the watch encrypts names, descriptions and comments before sending them, and your
passphrase is never sent to the server. As in OpenTodo's own apps, dates, priorities, the times of reminders, focus
sessions and everything in shared projects are not encrypted.

Unencrypted connections (`http://`) are only accepted for servers with a private address, such as those in your home network
or in a VPN.

## Signing in on the phone

The code on the watch opens a page on your phone. What you type there, including the passphrase of an encrypted
account, is encrypted on the phone with a key that is only in the code, and decrypted on the watch. A code works for ten
minutes at most. Once you have named your server, the watch asks it how you can sign in there. Before the watch signs in, it
shows the account and the server and asks you; with an API token, which does not say whose it is, it shows only the
server. If your server has a page for signing in a device, that page opens in your phone's browser and is between you and your
server.

If your server has ended the watch's access, the code on the watch opens your server's page directly, and nobody else is
involved. Otherwise there are two ways:

- **Over the internet** (the usual one): the page comes from `signin.opentodowear.mcdax.de`, and the encrypted messages
  go through a relay, `relay01.opentodowear.mcdax.de`. The developer runs both at Cloudflare. If that relay cannot be
  reached, the watch takes `signin2` and `relay02.opentodowear.mcdax.de` on the developer's own server. The relay gets the
  messages, the times and the IP addresses of the watch and the phone. It cannot decrypt the messages, deletes them after ten
  minutes at most, and writes no log of requests. Cloudflare can restore deleted messages, still encrypted, for up to 30
  days and may keep logs of its own. The host of the page sees the IP address of the phone, not what is in the code.
  Whoever controls that host could serve a different page; its files can be compared with the
  [published source](https://github.com/mcdax/OpenTodoWear/tree/main/signin-page).
- **In the same Wi-Fi**: the page comes directly from the watch, and no other server is involved. The encryption protects
  against someone listening in on the Wi-Fi. It does not protect against someone who can change the traffic in it, so use
  this only in a Wi-Fi you trust.

If you want neither, type on the watch.

## Voice input

Speech is turned into text by the speech recognition or keyboard installed on your watch. Their privacy policies
apply; the app receives only the text.

## Children

The app is not directed at children.

## Changes

Changes to this policy are published on this page. Earlier versions are in the
[history of this file](https://github.com/mcdax/OpenTodoWear/commits/main/docs/privacy.md).

## Contact

mcdax@smoluk.com
