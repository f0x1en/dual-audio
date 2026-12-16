# dual-audio

Play the same audio on several phones at once, in sync, to make it louder.

One rooted Android phone is the host. It captures the audio of any app (Spotify, YouTube, a local player) and serves it with [Snapcast](https://github.com/badaix/snapcast). The other phones, and the host itself, play it through the Snapcast Android app. Snapcast keeps every client in sync continuously, so playback does not drift over time.

## Synced Audio app (no root)

`host-app/` is one Android app (Android 10 or newer) for every phone, rooted or not.

- **Sync audio**: this phone shares what its apps play. It captures the audio with Android's playback capture, serves it to the other phones, and plays it itself in sync. **Calibrate phones** measures each phone's delay with the microphone.
- **Join synced audio**: this phone finds the sharing phone on the same Wi-Fi or hotspot by itself, plays in sync, and reconnects after a drop or network change.

The host also works with the Snapcast app as a client. Build: `cd host-app && gradle assembleDebug` (needs the Android SDK; set `sdk.dir` in `local.properties`).

The rest of this README describes the original rooted setup.

## How it works

- **snapserver** runs on the host in Termux (`pkg install snapcast-server`) and reads raw PCM from a pipe.
- **SnapCap** (`snapcap/SnapCap.java`) is a small `app_process` program that runs as the shell user. It uses Android's audio policy API to capture media audio from all apps and writes it to snapserver's pipe.
  - The Snapcast app is excluded from the capture, so the host plays the stream itself, in sync with everyone else, without an echo loop.
  - Captured apps are muted on the host. You only hear them through Snapcast.
- **SnapCap advertise** announces the server via mDNS (`_snapcast._tcp`), so Snapcast apps find the host on Wi-Fi or on the host's hotspot without typing an IP.
- **SnapCap autocal** measures each new phone's output delay with the host's microphone and sets its Snapcast latency (see [Sync between phone models](#sync-between-phone-models)).
- A **Magisk module** (`magisk/`). Its Action button switches the whole party on and off. Nothing runs at boot.

## Requirements

**Host phone**
- Android 13 or newer, rooted with Magisk
- [Termux](https://f-droid.org/packages/com.termux/) with `snapcast-server` and `darkhttpd`
- [Snapcast](https://github.com/badaix/snapdroid) app (`de.badaix.snapcast`)

**Other phones**
- Snapcast app. No root needed.

**Build machine**
- `adb` and `zip`

## Build

SnapCap is built on the host phone, against the phone's own framework, so no Android SDK is needed.

1. In Termux on the host:
   ```sh
   pkg install snapcast-server darkhttpd openjdk-21 d8 dex2jar
   ```
2. Copy the `snapcap/` folder to `~/snapcap` in Termux, then run:
   ```sh
   ~/snapcap/build.sh
   ```
   This writes `~/snapcap/snapcap.jar`.
3. On the computer, with the phone connected over adb:
   ```sh
   magisk/pack.sh
   ```
   This pulls the jar and writes `snapcast-host.zip`.
4. Install `snapcast-host.zip` in the Magisk app (Modules, Install from storage), then reboot.

## Use

1. In Magisk, open Modules and tap **Action** on **Snapcast Host**. This starts snapserver, the announcement, latency calibration and capture. The output shows the host's IP.
2. Open Snapcast on the host and on every other phone, then press play.
   - A phone that never connected before finds the host by itself.
   - A phone that connected on another network before: open its server settings, wait for the address to fill in, tap OK.
   - A phone without the Snapcast app: open `http://<host-ip>:1781/snapcast.apk` in its browser and install it. The host serves its own installed copy with darkhttpd. The Action output shows the full link.
3. Play music in any app on the host.
4. Tap **Action** again to stop everything. The host then plays audio normally.

### Sync between phone models

Snapcast keeps the clocks in sync, but every phone model adds its own fixed output delay (audio driver, DSP, Bluetooth). Two models can then play a constant few ms to 100+ ms apart.

The host fixes this by itself. When a phone connects for the first time, the host plays a short chirp once per second, first on its own speaker, then on that phone, and records both with its microphone. The difference becomes that phone's Snapcast latency. Snapcast stores it per phone, so this happens once per phone. The music on that phone and the host pauses for about 15 seconds.

- The host's Snapcast app must be connected. Keep the phone near the host, volume up.
- To redo every connected phone, for example after one switches to a Bluetooth speaker: `su -c sh /data/adb/modules/snapparty/calibrate.sh`
- Log: `/data/local/tmp/snapcal.log`. Calibrated phones: `/data/local/tmp/snapcal.done`.
- You can still set the latency by hand in the web UI at `http://<host-ip>:1780`.

## Notes

- Apps that opt out of audio capture are not captured.
- After switching networks, the Snapcast app keeps the old server address. Open its settings, tap **Scan for server** (or type the host IP), tap OK, then stop and play. Scan takes the first Snapcast server it finds, so check that the IP is the host's.
- Starting the server makes Termux exempt from battery optimization, because Android blocks the network of idle background apps.
- `snapcap/snapcapture.sh`, `snaphost.sh` and `snapplay.sh` are manual Termux scripts from before the Magisk module. `snapplay.sh` plays files into the pipe instead of capturing.

## Credits

- [Snapcast](https://github.com/badaix/snapcast) by Johannes Pohl (GPL-3.0). It is not included here, only used.
- The audio capture and fake-context approach in SnapCap is adapted from [scrcpy](https://github.com/Genymobile/scrcpy) (Apache-2.0).

## License

[Apache-2.0](LICENSE)
