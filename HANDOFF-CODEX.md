# Handoff for Codex: host volume down in Instagram does not work

Written 2026-12-16 21:00 by Claude Code. Repo: this one, branch `main`, last commit `7b1831a` (pushed).

## Goal

One Android app, "Synced Audio" (`host-app/`), for every phone, no root:
- **Host** ("Sync audio"): captures what other apps play (MediaProjection playback capture), serves it as a
  Snapcast stream, and plays its own copy in sync.
- **Guest** ("Join synced audio"): finds the host by mDNS, plays the stream in sync.

The user wants it simple: **on the host, the volume keys must change the synced volume in any app, up and down.**

## How the host's audio works (constraints, do not break)

- Other apps keep playing as media. **Host media volume must stay silent**, or the app plays directly from the
  host speaker about 1 s ahead of the synced copy (heard as "out of sync"). Playback capture does not depend on
  media volume or mute (verified: `peak 29242` in the log while media was muted).
- The host plays its synced copy on the **alarm stream** (`SyncPlayer(AudioAttributes.USAGE_ALARM)`),
  which capture ignores, so there is no echo loop. So "synced volume" = `STREAM_ALARM`.
- Code: `host-app/app/src/main/java/io/github/f0x1en/dualaudio/HostService.java`, method `start()`:
  `muteMedia()`, `volumeReceiver`, `session` / `volume` (VolumeProvider).

## What works now (all tested on the phones)

1. Volume keys on the home screen, in this app and in apps that don't handle keys themselves: they go to a
   remote-volume `MediaSession` ("Synced Audio", like Chromecast) whose `VolumeProvider` sets `STREAM_ALARM`.
   Up and down both work. (`MediaSession.setCallback()` is required, or volume callbacks never arrive.)
2. Instagram volume **up**: each press moves the alarm stream one step up.
3. Sync between phones: within about 2 ms over a 10 min soak; recovers from Wi-Fi gaps.

## The bug

**Instagram handles the volume keys itself**: it calls `adjustStreamVolume(STREAM_MUSIC, ADJUST_RAISE/LOWER, FLAG_SHOW_UI)`
directly and does not go through the media session. Evidence from `adb shell dumpsys audio`:

```
20:47:19:469 adjustStreamVolume(stream:STREAM_MUSIC dir:ADJUST_LOWER flags:0x1) from com.instagram.android
20:47:19:498 adjustStreamVolume(stream:STREAM_ALARM dir:ADJUST_LOWER flags:0x0) from io.github.f0x1en.dualaudio   <- first down works
20:48:18:811 adjustStreamVolume(stream:STREAM_MUSIC dir:ADJUST_LOWER flags:0x1) from com.instagram.android
... 26 more ADJUST_LOWER from Instagram until 20:48:24, and NO reaction from our app
20:48:51:150 adjustStreamVolume(stream:STREAM_MUSIC dir:ADJUST_RAISE flags:0x1) from com.instagram.android
20:48:51:161 setStreamVolume(stream:STREAM_MUSIC index:1 flags:0x0) from io.github.f0x1en.dualaudio
20:48:51:162 adjustStreamVolume(stream:STREAM_MUSIC dir:ADJUST_MUTE flags:0x0) from io.github.f0x1en.dualaudio
20:48:51:181 adjustStreamVolume(stream:STREAM_ALARM dir:ADJUST_RAISE flags:0x0) from io.github.f0x1en.dualaudio  <- up works
```

Current approach (`7b1831a`): keep media at index 1 **and muted**; listen to `android.media.VOLUME_CHANGED_ACTION`
and `android.media.STREAM_MUTE_CHANGED_ACTION`; a change to 2 / unmute = up, to 0 = down; then `muteMedia()`
(set index 1, `ADJUST_MUTE`) and step `STREAM_ALARM`. A 300 ms quiet window ignores the late broadcasts caused by
our own reset (Android reported our reset as a step down, which cancelled every up press).

Why down fails (likely, not proven): after one down, media ends at index 0 and muted and stays there
(the reset to 1 does not stick, or is undone). `ADJUST_LOWER` on a stream at 0 changes nothing, so Android
sends no broadcast and we never see the later presses. Check with
`adb -s R58T40LYT5N shell "dumpsys audio | grep -A7 '^- STREAM_MUSIC:'"` after one down press.
Note: `getStreamVolume(STREAM_MUSIC)` returns 0 while muted; `getLastAudibleStreamVolume` is not public API.
Broadcast extras used: `android.media.EXTRA_VOLUME_STREAM_TYPE`, `EXTRA_VOLUME_STREAM_VALUE`, `EXTRA_PREV_VOLUME_STREAM_VALUE`.

Ideas not tried yet:
- Find out why the reset to "1, muted" does not hold after a down, for example by logging the broadcast extras
  and `dumpsys audio` state after each step. Maybe re-assert after the quiet window ends.
- A baseline of index 2 or more, muted, so several downs stay visible before the next reset.
- An `AccessibilityService` that catches volume keys globally (works everywhere, but the user has to enable it
  in Settings, so it is less simple).
- Accept the limit and say in the app: "In Instagram, change volume from the Synced Audio slider."

## Phones (both on USB to the PC and on Wi-Fi "bruh")

- Host: Samsung **A235F**, serial `R58T40LYT5N`, 192.168.1.3, rooted (`su -c` works).
- Guest: Samsung **A20 (SM-A205F)**, serial `R58M923B2YR`, 192.168.1.7.
- Always `adb -s <serial>`.

## Build, install, start (works offline)

```sh
cd host-app && gradle --offline -q lintDebug assembleDebug     # lint must have 0 errors (8 warnings are old)
adb -s R58T40LYT5N install -r app/build/outputs/apk/debug/app-debug.apk
```

Installing kills sharing. To restart it on the host (1080x2408 screen):
1. `adb -s R58T40LYT5N shell am start -n io.github.f0x1en.dualaudio/.MainActivity`
2. **Before every tap**, check the screen: `adb -s R58T40LYT5N shell 'dumpsys window | grep mCurrentFocus'`.
   A blind tap once turned on Do Not Disturb.
3. If focus is `dualaudio.MainActivity`: tap "Sync audio" at `540 412`.
4. If focus is `MediaProjectionPermissionActivity`: tap "Start now" at `792 2210`.
5. Check: `adb -s R58T40LYT5N logcat -d -s DualAudio` shows `advertising Snapcast`, then `playback ... us off` every 5 s.

Guest (A20, 720x1560): open the app, tap "Join synced audio" at `360 349`. It reconnects by itself if the host restarts.

Other useful commands:
- Volumes: `adb -s R58T40LYT5N shell "dumpsys audio | grep -A7 '^- STREAM_ALARM:'"` (same for `STREAM_MUSIC`).
- Who changed volume: `adb -s R58T40LYT5N shell dumpsys audio | grep -E "Volume\(" | tail -20`.
- Set synced volume: `adb -s R58T40LYT5N shell cmd media_session volume --stream 4 --set 8`.
- Volume keys from the shell (`input keyevent KEYCODE_VOLUME_DOWN`) go to the media session, **not** to Instagram's
  handler, so they cannot reproduce this bug. Instagram has to be tested by the user on the phone.

## Test for the fix (user does it on the host)

1. Set synced volume to 8 (command above).
2. In Instagram, play a video. Press volume down 3 times, wait 2 s, press up 2 times.
3. Expected: `STREAM_ALARM` ends at 7, and media is still silent (muted or 0).
4. Also: hold volume down for 2 s. The volume should go down several steps.

## Project rules (from the user)

- Smallest change that fully works. No new dependencies.
- Commit each finished, working change and push (`git push`). No amending, no force-push.
- The user reads short, plain answers: say what to do next in one line.
