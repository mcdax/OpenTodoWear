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
| Data | `Model.kt` | Tasks, projects, labels, filters, completions, and the queued changes (`Op`). |
| | `TaskLogic.kt` | What a list contains and in which order, repeating tasks, postponing, goals. Plain Kotlin. |
| | `Store.kt` | Reads and writes the snapshot, the queue and the account; encrypts the token with a Keystore key. |
| | `Session.kt` | Who is signed in: loads the account, changes it, signs out. |
| | `Repository.kt` | The state every screen reads. Applies changes at once, queues, sends and replays them; undo. |
| | `BackgroundSync.kt` | Syncing while the app is closed (WorkManager), and the start of the next day. |
| Sign-in | `SignIn.kt` | Password → API token, with two-factor code; why it failed. |
| | `PhoneSignIn.kt` | Small HTTP server for the phone's browser, the encryption, the page (`assets/signin.html`). |
| | `QrCode.kt` | QR code encoder. |
| Screens | `MainActivity.kt`, `App.kt` | Start, extras of the debug build, navigation. |
| | `Lists.kt` | Menu, task lists, "More", undo. |
| | `TaskScreen.kt`, `AddScreen.kt`, `Editors.kt` | One task, adding a task, and the pages for date, priority and project. |
| | `SignInScreen.kt`, `PhoneScreen.kt`, `SettingsScreen.kt` | Signing in on the watch or the phone, settings. |
| | `CommonUi.kt`, `Input.kt`, `Texts.kt`, `Theme.kt` | Shared pieces: list frame, voice and keyboard input, dates as text, colours. |
| Outside the app | `Tiles.kt`, `Complications.kt`, `Surfaces.kt` | Tiles and complications from stored data, and refreshing them. |

## How a change travels

1. A screen calls `Repository`, which turns the change into an `Op`, writes the queue and applies it to the state.
2. The queue is sent in order; what can still be undone is passed over and sent later. No connection: it stays and is sent later, also with the app closed.
3. The server refuses a change for good: it is dropped and noted in the snapshot, the lists are loaded again and a
   dialog says so, after a restart if need be.
4. Whenever the lists are loaded, the changes still queued are applied on top of them.

Nothing is shown as done before it is written to the queue, not even the tick in the circle; if writing fails, a
dialog says so. A queue that cannot be read is set aside as `queue.unreadable.json`, a dialog says so, and it is taken
up again at a later start if it can be read then. A new task keeps the same
`Idempotency-Key` and content however often it is sent, so a lost answer never creates it twice.

Signing in as somebody else while changes are waiting asks first: the other account's folder is deleted once the new
account is stored.

Ticking off waits before it is sent, so "Undo" needs no request: seven seconds, or longer if the accessibility
settings of the watch ask for more time.

"Add task" sends the text to the server's own parser, so that dates, `#project`, `@label` and `p1` mean the same as
in the web app. Without a connection the text is kept and read by the server later.

## Build and test

Unit tests cover the logic. `ci/` has the emulator tests:

| File | Purpose |
|---|---|
| `demo_server.sh`, `seed_server.py` | A throwaway OpenTodo server with a demo account. |
| `flow_test.py`, `phone.mjs` | End-to-end test: operates the app, checks the result on the server. `phone.mjs` plays the phone. |
| `round_test.py` | Nothing is cut off at the round edge and long pages have a scroll indicator. |
| `screens.json`, `screens.py` | The screens of `/screens` and how to reach them. |
| `screens_*.py`, `collage.py` | Selection, checks, collages and the comment of `/screens`. |
| `create_avd.sh`, `boot_emulator.sh`, `emulator_clock.sh`, `avd_plan.py`, `warm_up_run.py` | Emulators and their caches. |
| `release_check.py` | The release build contains none of the test hooks. |
| `page_test.mjs` | The encryption of the sign-in page. |
