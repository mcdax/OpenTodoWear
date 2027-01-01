# Architecture

One Gradle module (`app`), one activity, Compose for Wear OS (Material 3). The watch talks to the OpenTodo server
itself; there is no phone app. All Kotlin files are in `app/src/main/java/de/mcdax/opentodowear/`. Rules that must hold:
[AGENTS.md](AGENTS.md).

```
screens, tiles, complications  ──read──▶  Repository.state  ◀──load──  snapshot.json
          │                                     ▲
          └──────── change ──▶ Repository ──────┘ applied at once
                                   │
                                   ▼
                            queue.json  ──in order──▶  Api  ──▶  OpenTodo server
```

Both files are in `files/accounts/<key>/`, one folder per account (server and user). Changes of one account can therefore
never reach another one.

## Layers

| Layer | Files | Purpose |
|---|---|---|
| Server | `Api.kt` | The OpenTodo REST API: requests, answers, stable error codes. The only file that talks to the server. |
| | `Access.kt` | The access an account shows the server. That of a device ends after an hour: renewed once for the whole app, and stored before it is used. |
| | `ChangeLog.kt` | The server's change log (`/sync`), for what REST does not offer: preferences, focus, reminders, comments, new encrypted tasks. |
| Data | `Model.kt` | Tasks, projects, labels, filters, completions, and the queued changes (`Op`). |
| | `TaskLogic.kt` | What a list contains and in which order, repeating tasks, postponing, goals. Plain Kotlin. |
| | `Filter.kt`, `QuickAdd.kt` | Saved filters and the line typed for a new task, read on the watch: for encrypted accounts, whose texts the server cannot read. |
| | `Habits.kt` | What a habit counts today, what a tap on it means, and which tile rows show it. Plain Kotlin. |
| | `Focus.kt` | The focus timer: phases, breaks, the logged time. Plain Kotlin. |
| | `Store.kt` | Reads and writes the snapshot, the queue and the account; encrypts the tokens and the account key with a Keystore key. |
| | `Session.kt` | Who is signed in: loads the account, changes it, signs out. |
| | `Repository.kt` | The state every screen reads. Applies changes at once, queues, sends and replays them; undo. |
| | `Reminders.kt` | When a task's reminders are due, by the rules of the server, and how they are changed. |
| | `Repeats.kt` | The dates of a repeating task, by the rules of the server: to remind of one while the last is still open. Plain Kotlin. |
| | `BackgroundSync.kt` | Syncing while the app is closed (WorkManager), and the start of the next day. |
| Encryption | `Crypto.kt` | OpenTodo's end-to-end encryption: passphrase → account key, sealing and opening a field. Plain Kotlin. |
| | `Encrypted.kt` | An encrypted account: unlocking it, opening what the server sent, sealing what is sent. |
| Sign-in | `SignIn.kt` | Password → API token, with two-factor code; why it failed. |
| | `DeviceSignIn.kt` | Signing in on the server's own page, with single sign-on: what a server offers, the code, waiting for the approval. |
| | `PhoneSignIn.kt` | Acts on what the phone sends: signs in or unlocks, asks on the watch before it does. |
| | `Dialogue.kt` | The conversation with the phone: sealed questions and answers in rounds ([protocol](relay/PROTOCOL.md)). The same for both ways. |
| | `RelayLink.kt`, `PhoneServer.kt` | The two ways: a relay on the internet, or a small HTTP server on the watch for the same Wi-Fi. |
| | `PhoneController.kt` | "Sign in on phone" from the code to the end, independent of the screen. |
| | `QrCode.kt` | QR code encoder. |
| Screens | `MainActivity.kt`, `App.kt` | Start, extras of the debug build, navigation. |
| | `Lists.kt` | Menu, task lists, undo. |
| | `TaskScreen.kt`, `AddScreen.kt`, `Editors.kt`, `ReminderEditor.kt` | One task, adding a task, and the pages for date, priority, project, labels and reminders. |
| | `CommentsScreen.kt` | The comments of a task. |
| | `HabitsScreen.kt` | The habits of today, and one habit. |
| | `FocusScreen.kt` | Starting a focus session, and the running timer. |
| | `SignInScreen.kt`, `PhoneScreen.kt`, `BrowserScreen.kt`, `SettingsScreen.kt`, `LookScreen.kt` | Signing in and unlocking on the watch or the phone, signing in again on the server's page, settings, appearance. |
| | `AllowScreen.kt` | The offer to allow notifications and exact alarms, once after signing in. |
| | `CommonUi.kt`, `Input.kt`, `Texts.kt`, `Look.kt`, `Theme.kt`, `AppIcon.kt` | Shared pieces: list frame, voice and keyboard input, dates as text; what can be chosen about the appearance and the colours, type and shapes that follow from it; the icon in the launcher. |
| Outside the app | `Tiles.kt`, `Complications.kt`, `Surfaces.kt` | Tiles and complications from stored data, and refreshing them. |
| | `ReminderAlarm.kt` | The alarm for the next reminder, its notification and the buttons on it. |
| | `FocusAlarm.kt` | The running session on the watch face, and the alarm at the end of a phase. |
| | `ExactAlarms.kt` | Whether both may ring on the minute, and the way to the system's page for it. |

## How a change travels

1. A screen calls `Repository`, which turns the change into an `Op`, writes the queue and applies it to the state.
2. The queue is sent in order; what can still be undone is passed over and sent later. No connection: it stays and is sent later, also with the app closed.
3. A limit of the account, or a field an older server does not know: the change stays, together with what builds on it,
   and is tried again with the next sync; the others go on. The server refuses a change for good: it is dropped and noted in the snapshot, the lists are loaded again and a
   dialog says so, after a restart if need be.
4. Whenever the lists are loaded, the changes still queued are applied on top of them.

Nothing is shown as done before it is written to the queue, not even the tick in the circle; if writing fails, a
dialog says so. A queue that cannot be read is set aside as `queue.unreadable.json`, a dialog says so, and it is taken
up again at a later start if it can be read then. A new task keeps the same
`Idempotency-Key` and content however often it is sent, so a lost answer never creates it twice.

Signing in as somebody else while changes are waiting asks first: the other account's folder is deleted once the new
account is stored.

Ticking off waits before it is sent, so "Undo" needs no request: seven seconds unless set otherwise, or longer if the accessibility
settings of the watch ask for more time.

"Add task" sends the text to the server's own parser, so that dates, `#project`, `@label` and `p1` mean the same as
in the web app. Without a connection the text is kept and read by the server later. With an encrypted account the watch
reads the line itself (`QuickAdd.kt`), as the web app does.

## Encrypted accounts

The passphrase unwraps the account key that the server stores wrapped (`GET /encryption/keys`). It is used once and
not kept; the account key is stored next to the token, encrypted with a Keystore key. Names, descriptions and queries
are opened when the lists are loaded and sealed right before they are sent. New tasks, new labels and
comments go through `/sync`; changes to a task use the same REST calls as for other accounts, a changed name or
description sealed.

Without the key the account is locked: the app shows no lists and sends nothing, so that no text ever reaches the
server unsealed. The same happens if the server says that encryption is off for an account the watch knows as
encrypted, until the user confirms it on the watch.

The format the watch writes (`enc:v1:`) does not tell the age of a field: a server could hand out an earlier version of
the same field without the watch noticing. The newer `enc:v2:`, which the watch only reads, has a time stamp in it.

## Signing in on the phone

The code on the watch opens a page on the phone; the two exchange sealed questions and answers in rounds, by
[relay/PROTOCOL.md](relay/PROTOCOL.md). Over the internet the messages go through a relay (`relay/`), in the same Wi-Fi
straight to the watch. If the relay cannot be reached, the watch offers the Wi-Fi; it never changes over by itself.

The page is in `app/src/main/assets/signin/`, once for both ways: the watch serves it from there in the Wi-Fi, and
`signin-page/` hosts the same files for the internet. A change to it or to the protocol has to keep working with versions
of the app that are already installed.

Before the first request to a server the watch asks whether to sign in there as this account; somebody else could have
photographed the code.

## Focus timer

A session is one preference of the account (`focus_run`) and a time entry, both in the change log, so every app of the
account shows the same one. The timer is computed from its start time; nothing runs in the background. An alarm
vibrates at the end of a phase, but only for sessions this watch changed last. The sound and alert settings of the web
app are not used.

## Baseline profile

`app/src/main/baselineProfiles/baseline-prof.txt` makes Android compile the app's own code and the libraries it leans on
most ahead of time instead of while the app is being used. The rules are written for the names before R8, which rewrites
them. `ci/profile_check.py` checks in CI that the release contains the profile.

Stores compile at installation; after installing over adb it happens later, while the watch is idle, or at once with
these two commands (the first hands the app's profile to the system; without it, the second finds none and compiles
nothing):
`adb shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE de.mcdax.opentodowear/androidx.profileinstaller.ProfileInstallReceiver`
`adb shell cmd package compile -m speed-profile -f de.mcdax.opentodowear`

## Build and test

Unit tests cover the logic. `ci/` has the emulator tests:

| File | Purpose |
|---|---|
| `demo_server.sh`, `seed_server.py`, `seed_encrypted.mjs` | A throwaway OpenTodo server with a demo account and an encrypted one. |
| `on_cloudflare.sh` | Waits until an address is served by Cloudflare; for the workflow that deploys the phone sign-in. |
| `flow_test.py`, `phone.mjs`, `demo_relay.sh` | End-to-end test: operates the app, checks the result on the server. `phone.mjs` plays the phone: the real page in Chrome, through a relay of its own. |
| `round_test.py` | Nothing is cut off at the round edge and long pages have a scroll indicator. |
| `screens.json`, `screens.py` | The screens of `/screens` and how to reach them. |
| `screens_*.py`, `collage.py` | Selection, checks, collages and the comment of `/screens`. |
| `create_avd.sh`, `boot_emulator.sh`, `emulator_clock.sh`, `avd_plan.py`, `warm_up_run.py` | Emulators and their caches. |
| `release_check.py` | The release build contains none of the test hooks. |
| `profile_check.py` | The release build tells Android what to compile ahead of time. |
