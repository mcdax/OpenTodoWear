---
title: OpenTodoWear – Privacy policy
---

# Privacy policy

OpenTodoWear ("the app") is a Wear OS app for the tasks on your OpenTodo server. This policy describes what happens with
your data. Last updated: 27 December 2026.

## Summary

The developer of the app does not collect any of your data and cannot read any of it. The app has no analytics, no
advertising, no crash reporting and no tracking. It connects only to the server you enter.

## What the app stores on your watch

- Your tasks, reminders, projects, labels and filters, the comments you last read, changes not yet sent, and the
  settings of the app.
- The address of your server, your e-mail address or name, and an access token. The token is encrypted with a key from
  the Android Keystore; the rest is in the app's private storage, which other apps cannot read. Your password is never
  stored.
- If your account uses end-to-end encryption: the key of your account, encrypted with a key from the Android Keystore.
  Your passphrase is never stored. The decrypted tasks are in the app's private storage like those of other accounts.

Reminders and the focus timer show the name of the task in a notification on the watch. You can turn the names off under
**Settings → Times and reminders**; an account that is locked shows none.

This data stays on the watch. It is excluded from Android backups. Signing out deletes all of it except the
app's settings and revokes the token on the server if it can be reached. An API token that you entered yourself is not
revoked: you manage it on your server. Uninstalling the app deletes everything on the watch.

## What the app sends, and to whom

The app connects to the OpenTodo server that you enter. It sends your e-mail address, password and, if used,
two-factor code when you sign in, and when it syncs your changes, including focus sessions and the time logged with
them. How that server handles your data is up to its operator.

With end-to-end encryption, the watch encrypts names, descriptions and comments before sending them, and your
passphrase is never sent to the server. As in OpenTodo's own apps, dates, priorities, the times of reminders, focus
sessions and everything in shared projects are not encrypted.

Unencrypted connections (`http://`) are only accepted for servers with a private address, such as those in your home network
or in a VPN.

## Signing in on the phone

The code on the watch opens a page that comes directly from the watch, over your Wi-Fi. No other server is involved.
The page encrypts what you type, including the passphrase of an encrypted account, with a key that is only in the
code. This protects against someone listening in on the Wi-Fi. It does not protect against someone who can change the
traffic in it: use this only in a Wi-Fi you trust, or type on the watch. The watch serves the page only while the code
is on screen, for five minutes at most.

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
