# AGENTS.md

Instructions for coding agents. Humans: see [README.md](README.md) and [CONTRIBUTING.md](CONTRIBUTING.md).

OpenTodoWear is a standalone Wear OS app for OpenTodo: Kotlin, Compose for Wear OS (Material 3), one Gradle module
(`app`), AGPL. [architecture.md](architecture.md) maps every source file to a layer.

## Commands

```sh
./gradlew testDebugUnitTest                              # all JVM unit tests
./gradlew testDebugUnitTest --tests "*.RepositoryTest"   # one test class
./gradlew assembleDebug                                  # debug build
./gradlew lintDebug                                      # Android lint; errors fail the `tests` check
(cd signin-page && npm ci --ignore-scripts && npm test)  # the page of the phone sign-in, in Chrome
(cd relay && npm ci && npm test)                         # the relay of the phone sign-in
```

Run the unit tests before every push. Also run `assembleDebug` when you change resources or build files.

## Tests

Every change that alters behaviour or appearance comes with a test that would fail without the change. The table in
[CONTRIBUTING.md](CONTRIBUTING.md) says which kind. In short:

- Logic: JUnit 4 test in `app/src/test/`. Plain JVM, no Robolectric, no Android classes. Move the logic out of
  composables first.
- Behaviour on the watch: a step in `ci/flow_test.py`.
- Appearance: a screen in `ci/screens.json`, and in `ci/round_test.py` if it is a new page.
- Never weaken, skip or delete a test to get a green check.

You cannot run the emulator tests by pushing: a maintainer comments `/test` on the pull request.

## Architecture rules

- Screens read `Repository.state` and call `Repository`; only `Api.kt` talks to the server.
- A change shows at once: `Repository` applies it to the stored lists and queues an `Op`. The queue is written to disk
  before the screen changes and is replayed on top of whatever the server returns. A new kind of change is a new `Op`,
  not a direct request from a screen.
- Changes must be safe to send twice: a request can succeed without its answer arriving.
- What a list contains and in which order is decided in `TaskLogic.kt`, without Android classes. The server's own rules
  (see the OpenTodo documentation) are the reference.
- Tiles and complications show stored data and never wait for the network.
- The password is used once to create an API token, the passphrase once to unwrap the account key; neither is ever
  stored. Token and account key are encrypted with a Keystore key.
- Nothing of an encrypted account may reach the server readable: without the key the app sends nothing.
- Everything a user can read is in `strings.xml`, that of the page on the phone in `assets/signin/texts.js`, both in all
  16 languages (`TranslationsTest`).
- On round displays nothing may be cut off at the sides, at any scroll position (`ci/round_test.py`).
- Test hooks belong into the debug build only: behind `BuildConfig.DEBUG`, and `ci/release_check.py` looks for them.

## Working rules

- Stay within the task. No unrelated refactoring or reformatting.
- When you add, remove or rename a source file, update the layer table in `architecture.md`.
- Never commit `local.properties`, and never print its contents in logs, commits or pull requests. Release builds read
  the signing key from it.
- English for code, comments, commits, pull requests and docs. Translations in `strings.xml` are the only exception.

## Pull requests

- Use the sections of `.github/pull_request_template.md` as the pull request body and fill in every one.
- Pull requests are squash-merged. Write the title as the final commit message: a short imperative sentence.
- Merge only when the maintainer asks you to, and only once `tests` is green.

## Code Review Rules

When reviewing, flag:

- Requests to the server outside `Api.kt`, or changes that bypass the queue.
- A queued change that does something else when it is sent twice, or that can get lost when the app is closed.
- File or network access on the main thread.
- User-visible text hard-coded in Kotlin or missing from a `values*/strings.xml`.
- A behaviour change without a test, or a test that was weakened, skipped or deleted.
- Passwords, passphrases, tokens, account keys or the key of the phone sign-in in logs of the release build.
- Texts of an encrypted account that are sent without being sealed.
- Credentials or contents of `local.properties`.
