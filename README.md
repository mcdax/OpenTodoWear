# OpenTodoWear

<a href="https://play.google.com/store/apps/details?id=de.mcdax.opentodowear"><img src="docs/google-play-badge.png" alt="Get it on Google Play" height="80"></a>

Unofficial, standalone Wear OS app for the tasks on your [OpenTodo](https://github.com/OpenTodoApp/OpenTodo) server:
see what is due, tick it off, add tasks by voice, and focus on one. It needs no phone app; the watch talks to your
server itself, also with end-to-end encryption.

Without Google Play, you can install the APK from the
[latest release](https://github.com/mcdax/OpenTodoWear/releases/latest), see [Install](#install).

Not affiliated with OpenTodo, Todoist or Google.

## Video

<a href="https://youtu.be/Q4xuK8yehLE"><img src="docs/screenshots/video.jpg" width="720" alt="Watch the OpenTodo Wear video on YouTube (1 minute)"></a>

## Screenshots

<table>
<tr><td align="center" width="33%"><img src="docs/screenshots/01-today.png" width="170" alt="Today, the start screen"><br><sub>Today, the start screen</sub></td><td align="center" width="33%"><img src="docs/screenshots/02-menu.png" width="170" alt="Menu"><br><sub>Menu</sub></td><td align="center" width="33%"><img src="docs/screenshots/03-undo.png" width="170" alt="Ticked off, with undo"><br><sub>Ticked off, with undo</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/04-add-task.png" width="170" alt="Add a task"><br><sub>Add a task</sub></td><td align="center" width="33%"><img src="docs/screenshots/05-task.png" width="170" alt="A task"><br><sub>A task</sub></td><td align="center" width="33%"><img src="docs/screenshots/06-date.png" width="170" alt="Date and time"><br><sub>Date and time</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/16-reminders.png" width="170" alt="Reminders of a task"><br><sub>Reminders of a task</sub></td><td align="center" width="33%"><img src="docs/screenshots/17-reminder.png" width="170" alt="A reminder"><br><sub>A reminder</sub></td><td align="center" width="33%"><img src="docs/screenshots/18-comments.png" width="170" alt="Comments"><br><sub>Comments</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/07-upcoming.png" width="170" alt="Upcoming"><br><sub>Upcoming</sub></td><td align="center" width="33%"><img src="docs/screenshots/08-important.png" width="170" alt="Important"><br><sub>Important</sub></td><td align="center" width="33%"><img src="docs/screenshots/09-focus.png" width="170" alt="Focus timer"><br><sub>Focus timer</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/19-habits.png" width="170" alt="Today's habits"><br><sub>Today's habits</sub></td><td align="center" width="33%"><img src="docs/screenshots/20-habit.png" width="170" alt="A habit"><br><sub>A habit</sub></td><td align="center" width="33%"><img src="docs/screenshots/21-tile-habits.png" width="170" alt="Tile: habits"><br><sub>Tile: habits</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/10-tile-tasks.png" width="170" alt="Tile: next tasks, to tick off"><br><sub>Tile: next tasks, to tick off</sub></td><td align="center" width="33%"><img src="docs/screenshots/11-tile-day.png" width="170" alt="Tile: day progress"><br><sub>Tile: day progress</sub></td><td align="center" width="33%"><img src="docs/screenshots/12-tile-goals.png" width="170" alt="Tile: goals"><br><sub>Tile: goals</sub></td></tr>
<tr><td align="center" width="33%"><img src="docs/screenshots/13-complications.png" width="170" alt="Complications"><br><sub>Complications</sub></td><td align="center" width="33%"><img src="docs/screenshots/14-phone-sign-in.png" width="170" alt="Sign in on the phone"><br><sub>Sign in on the phone</sub></td><td align="center" width="33%"><img src="docs/screenshots/15-unlock.png" width="170" alt="Unlock an encrypted account"><br><sub>Unlock an encrypted account</sub></td></tr>
</table>

## Features

- **Lists:** Inbox, Today with what is overdue and what you highlighted for today, Upcoming, Important (priority 1 and 2), your
  favourites, and all projects, labels and filters.
- **Tick off** with the circle in front of a task. "Undo" stays for a few seconds. Repeating tasks move on to their
  next date.
- **Add tasks by voice or keyboard** in one go: "Buy milk tomorrow 6pm #Home p1". Your server reads the line,
  so it understands the same as in the web app, in the same languages. (With end-to-end encryption the watch reads it
  itself, in English and German. OpenTodo itself does not read Japanese, Korean, Chinese and Ukrainian dates; use
  English ones there: "tomorrow 6pm".) Check and change the result before saving.
- **Change tasks:** name, description, date and time, deadline, priority, project and labels; add sub-tasks; highlight
  a task for today; delete it. "Tomorrow", "Next week", "In 30 minutes" and skipping a repeating task's date are one
  tap away.
- **Reminders:** the watch vibrates by itself when a task is due, also offline and with the app closed. Every task can
  have several: before its date or deadline, or at a fixed time. Tick the task off or put it off right in the
  notification; what you answer on one device is gone from the others.
- **Comments:** read those of a task and dictate or type your own.
- **Focus timer:** pomodoro or stopwatch for a task, with breaks. The session belongs to your account: start it on
  the watch and stop it in the web app, or the other way round. The watch vibrates when a phase is over, and the time
  is logged on the task.
- **Habits:** today's habits on a page and a tile of their own, with a ring for the day. Tap the circle to keep one,
  count up an amount such as glasses of water, or open it for the tiny version, to skip the day and to see its streak.
  If you have habits, Today shows them above the tasks, or below if you set it so.
- **End-to-end encryption:** enter your passphrase once, on the phone or on the watch. The watch then encrypts and
  decrypts itself; the server never sees the passphrase or your texts. (Shared projects are not encrypted in OpenTodo.)
- **Works offline:** changes show at once and are sent when there is a connection again, also while the app is closed.
- **Four tiles:** the next tasks and the habits, to tick off right there; progress of the day; daily and weekly goal.
- **Five complications:** progress of the day, daily goal, weekly goal, next task, and a shortcut.
- **Sign in on the phone:** scan the code on the watch and type the password on the phone. It works on any network,
  through a relay that cannot read what it passes on, or without any other server if both are in the same Wi-Fi.
  Two-factor codes and API tokens work too.
- **Single sign-on:** if your server has it, sign in on the server's own page in the phone's browser and compare the code
  with the one on the watch. This needs an OpenTodo server newer than 1.35.
- 16 languages: Chinese (simplified and traditional), Dutch, English, French, German, Italian, Japanese, Korean,
  Polish, Portuguese (Brazil), Russian, Spanish, Swedish, Turkish and Ukrainian. Tell me if a translation sounds off.
- **Your colours, your font:** eight accent colours, vivid or toned down, three backgrounds, buttons, corners, five fonts,
  four text sizes, two sets of icons, and the app's own icon in eight colours. A new app is black, with round
  dark grey buttons and the watch's own font.
- No analytics, no tracking.

Not possible on the watch: assigning tasks, reminders at a place, and creating projects or filters. If you say
something the watch cannot set while adding a task, such as time spent, the whole sentence is kept in its description;
in an encrypted account those words stay in the name. A reminder set on another device reaches the watch with its next
sync, by default within half an hour. An encrypted account is unlocked with its passphrase, not with the recovery key.

### Layout and shortcuts

By default the app starts in Today, with Add and Menu above the list. The menu shows every list on one
page: Inbox, Today, Important, Upcoming, favourites, projects, labels and filters. A task likewise
shows everything you can do with it on one page, the most common actions first.
Under **Settings → Layout and shortcuts** you can change the start screen, hide the time at the top, show or hide
tile times, choose where the tile's plus adds a task, or turn the watch face shortcut into a dictation button.
Dictation always opens a preview and never saves until you confirm. **Settings → Times and reminders** sets how
long "Undo" is offered, by how much a task is put off, whether the watch reminds you, and whether notifications name
the task. About how often the app syncs in the background is set right below that switch; Android decides when exactly.
From Android 14 on an app may only ring on the minute if you let it. The watch offers **Allow exact alarms** with the
reminders of a task and before the timer starts; without it, both may come late.

## Install

You need a watch with Wear OS 3 or later and an OpenTodo server (tested with 1.32) that the watch can reach.
`https://` is required, except for servers with a private address (such as `192.168.…` or a VPN like Tailscale).

The easiest way is [Google Play](https://play.google.com/store/apps/details?id=de.mcdax.opentodowear), on the watch
or from your phone. A new version can take a few days to get there.

### Without Google Play

Download `opentodowear-<version>.apk` from the [latest release](https://github.com/mcdax/OpenTodoWear/releases/latest).
Then, on the watch, turn on the developer options (in the settings under "About", tap the build or software version
seven times), and in them "ADB debugging" and "Wireless debugging". Phone or computer and watch have to be in the same
Wi-Fi.

**From an Android phone**, with the free app
[Wear Installer 2](https://play.google.com/store/apps/details?id=org.freepoc.wearinstaller2) (not made by me):

1. Enter the IP address shown under "Wireless debugging" on the watch and tap "Done".
2. On the watch, tap "Pair new device". On the phone, choose "Pair with watch" in the menu and enter the pairing code,
   a space and the pairing port.
3. Enter the port that the watch now shows after its IP address. It is a different one from the pairing port.
4. Choose "Custom APK", pick the downloaded file and tap "Install".

If it does not connect, its [help page](https://freepoc.org/wear-installer-2-help-page/) has more hints.

**From a computer**, with [adb](https://developer.android.com/tools/adb): `adb pair <address>` and
`adb connect <address>`, both shown under "Wireless debugging", then `adb install opentodowear-<version>.apk`.

Turn "Wireless debugging" off again afterwards.

Updates install over it the same way and keep everything. Both versions are signed with the same key, so you can also
switch to Google Play later without signing in again.

## Build

```sh
./gradlew assembleDebug    # JDK 21 and the Android SDK
```

Release builds are signed with the key named in `local.properties` (`signing.storeFile`, `signing.storePassword`,
`signing.keyAlias`, `signing.keyPassword`) or in the environment (`SIGNING_STORE_FILE`, `SIGNING_STORE_PASSWORD`,
`SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`), otherwise with the debug key.

## Tests

- **Unit tests:** `./gradlew testDebugUnitTest`. They run with lint and the build on every push to a pull
  request ([Tests](.github/workflows/tests.yml)). Pull requests that only change documentation need no tests.
- **Emulator tests:** a maintainer comments `/test` on a pull request. The app then runs on Wear OS 7, 5, 4 and 3, on
  Android 11 without Wear OS and on a round display, against a throwaway OpenTodo server: signing in from the phone,
  ticking off, undo, repeating tasks, adding, changing, deleting, reminders, comments, filters, the focus timer, offline use, an encrypted
  account, signing out. The full run is required
  before merging; `/test wear-os-7` runs one job as a quick check.
- **Screenshots:** `/screens` posts before/after collages of every screen in [`ci/screens.json`](ci/screens.json) on
  several watch sizes; `/screens lists` takes one group. Adding a screen is one entry in that file.
- **Warm-up caches:** the [warm-up workflow](.github/workflows/warm-up.yml) stores booted emulators and the "before"
  screenshots of `main`, so that `/test` and `/screens` start faster.
- **Pull requests from forks** get the same checks. Jobs that run their code have read-only access and no secrets.

Which test a change needs: [CONTRIBUTING.md](CONTRIBUTING.md). How it is built: [architecture.md](architecture.md).
What happens with your data: [privacy policy](docs/privacy.md).

## License

AGPL-3.0-or-later, see [LICENSE](LICENSE).

The app contains the fonts Inter, Nunito, Lora and JetBrains Mono (SIL Open Font License 1.1) and icons by
[Lucide](https://lucide.dev) (ISC); their licences are in [app/src/main/assets/licenses](app/src/main/assets/licenses).
