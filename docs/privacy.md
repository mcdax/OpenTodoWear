---
title: OpenTodoWear – Privacy policy
---

# Privacy policy

OpenTodoWear ("the app") is a Wear OS app for the tasks on your OpenTodo server. This policy describes what happens with
your data. Last updated: 26 December 2026.

## Summary

The developer of the app does not collect any of your data and cannot read any of it. The app has no analytics, no
advertising, no crash reporting and no tracking. It connects only to the server you enter.

## What the app stores on your watch

- Your tasks, projects, labels and filters, changes not yet sent, and the settings of the app.
- The address of your server, your e-mail address or name, and an access token. The token is encrypted with a key from
  the Android Keystore; the rest is in the app's private storage, which other apps cannot read. Your password is never
  stored.

This data stays on the watch. It is excluded from Android backups. Signing out deletes all of it except the
app's settings and revokes the token on the server if it can be reached. An API token that you entered yourself is not
revoked: you manage it on your server. Uninstalling the app deletes everything on the watch.

## What the app sends, and to whom

The app connects to the OpenTodo server that you enter. It sends your e-mail address, password and, if used,
two-factor code when you sign in, and your changes when it syncs. How that server handles your data is up to its
operator.

Unencrypted connections (`http://`) are only accepted for servers with a private address, such as those in your home network
or in a VPN.

## Signing in on the phone

The code on the watch opens a page that comes directly from the watch, over your Wi-Fi. No other server is involved.
The page encrypts what you type with a key that is only in the code. This protects against someone listening in on the
Wi-Fi. It does not protect against someone who can change the traffic in it: use this only in a Wi-Fi you trust, or
sign in on the watch. The watch serves the page only while the code is on screen,
for five minutes at most.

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
