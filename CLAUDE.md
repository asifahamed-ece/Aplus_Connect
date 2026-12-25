@AGENTS.md

# Checklist for the next review

State as of 2026-12-23: 1.1.7 released, PR #18 merged after it (unreleased).
Tick or delete items as they are done. Line references move; search for the
name if a line does not match.

## Not tested yet

Automated checks cover some of these, but nobody has recorded seeing them work
on a real phone and desktop.

**Media players**
- [ ] Play, pause, next and seek reach only the selected app when two are open.
- [ ] A YouTube video that is paused: its player disappears, because the app
      reports "stopped". Decide whether to keep such players for a while.
- [ ] Covers come back after a reconnect.
- [ ] Old phone app with the new desktop still shows a single player.
      (New phone app with the 1.1.6 desktop was tested and works.)
- [ ] Two phones at once: the same app on both shares one player.

**Pairing**
- [ ] Five wrong codes cancel the code, and the phone waits for the user
      instead of retrying.
- [ ] Hiding, minimising or closing the desktop window ends pairing.
- [ ] "Forget pairing" on the phone, then pairing again with a new code.
- [ ] Pairing one phone with a second computer.

**Phone app**
- [ ] The off switch stays off after a phone reboot and after an app update.
- [ ] The clipboard page is smooth with hundreds of clips, in light and dark.
- [ ] Tapping mirror-request and file-transfer notifications opens one copy of
      the app, not a second one on top.

**Desktop**
- [ ] The 1.1.7 AppImage starts by itself after a real login or reboot.
- [ ] A build made after PR #18, from a fresh `npm install`, starts and shows
      notifications and media players.
- [ ] X11 session, and a desktop other than Hyprland + Caelestia (KDE, GNOME).

## Known bugs, not fixed

Most important first.

- [ ] **Failed downloads are shown as saved** after a write error or a short
      file (`services/companion.js`, incoming file handling).
- [ ] **A dropped connection leaves a partial file**, with no failure shown.
      "Receiving…" can also stay on the phone.
- [ ] **Sending several files to the phone mostly fails.** The phone takes one
      at a time, so the desktop needs a queue.
- [ ] **Clipboard sync "off" is not fully honoured.** The desktop still accepts
      phone copies (`services/clipboard.js`), and the phone's own switch is
      saved but never checked.
- [ ] **ADB file search breaks on special characters**; `$(...)` runs on the
      phone (`searchFiles` in `services/file-transfer.js`).
- [ ] `paired-devices.json` is written readable by other users
      (`services/companion.js`); it should be mode 600.
- [ ] The start of each synced clip is written to the log (`main.js`).
- [ ] The CI syntax check only covers the first file: `node --check` ignores the
      rest, so `.github/workflows/ci.yml` needs a loop.
- [ ] Auto-discovered wireless phones are labelled USB (`services/adb.js`).
- [ ] Non-English letters in file names become `_` on the phone
      (`IncomingFile.kt`).
- [ ] Notification history is lost when the ADB poller restarts
      (`services/notifications.js`).
- [ ] `HistoryScreen.kt` builds every row at once, as the clipboard page used to.
- [ ] The video port accepts 2 MiB messages before login, and idle connections
      never time out.
- [ ] Sharing a file from another app: check the URI handling in
      `deliverSendFile` (`CompanionService.kt`).

## Things that caught us out

**Testing**
- Unit tests missed bugs that only showed on the real phone: package names shown
  instead of app names, a dead media player left after quitting, and the wrong
  player mode after a reconnect. Test on the phone before releasing.
- Run `npm test` with `HOME` set to a scratch folder, so it cannot touch the
  real pairing data.
- Only one copy of the desktop app can run. Quit the installed one first, or you
  are testing the old version.
- Every program the app starts can inherit its open sockets. Get D-Bus
  connections from `services/session-bus.js`, never from `dbus.sessionBus()`.
- Wireless debugging changes its port. Use `adb mdns services` to find it again.

**Releasing**
- `main` only accepts a pull request that is up to date with it.
- Change the version everywhere: `package.json`, `package-lock.json` (twice),
  `build.gradle.kts` (name and code), `README.md`, `CHANGELOG.md`,
  `companion-status.md` and `AUR_SUBMISSION_STEPS.md`.
- Build the APK on the same machine as before. It uses the local debug key, and
  a different key forces users to uninstall and lose their pairing.
- Keep `+` out of `build.productName`; electron-builder refuses it.
- On a slow network, download the Electron zip with `curl -C -`, check its
  SHA-256 and pass its folder as `-c.electronDist=`.
- Upload to a draft release, compare the SHA-256 of each file, then publish. An
  upload can freeze without failing.
- The README's keyboard link points to v1.1.2, the last release with that APK.
- Replace `~/.local/bin/A-Plus-Connect.AppImage`; Hyprland starts it at login.
