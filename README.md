# Android TV AirPlay

**An AirPlay receiver for Android TV, made for [Clean Your TV](https://github.com/Gathin23/cleanyourtv).**
Your TV shows up in **Screen Mirroring** on iPhone, iPad and Mac and in the AirPlay menu of Apple Music,
just as an Apple TV would. There is no app to open on the phone and nothing to start on the TV: it starts with
the TV, waits quietly in the background, opens the picture when you start mirroring and goes back to Home
when you stop.

![The TV ready for AirPlay](docs/ready.jpg)

**Quick start:** paste [PROMPT.md](PROMPT.md) into your coding agent and it installs the app on your TV, or
run `./install.sh <tv ip>` yourself.

## Built for Clean Your TV

[Clean Your TV](https://github.com/Gathin23/cleanyourtv) takes the bloat off an Android TV and gives it a calm
home screen. Its own launcher stays offline on purpose, so a network receiver like this one lives in its own
repository, built to sit next to it:

- **Built and tested on a TCL Android TV cleaned with Clean Your TV** (TCL BeyondTV2, Android TV 9) running
  its launcher, and works alongside its add-ons.
- **An AirPlay card on Home:** the app declares a Clean Your TV
  [module card](https://github.com/Gathin23/cleanyourtv/blob/main/docs/modules.md). Answer **Show card** once
  and an AirPlay tile appears in the dock, which opens the "Ready for AirPlay" screen.
- **Same way of working:** installed over ADB with an agent prompt ([PROMPT.md](PROMPT.md)) that follows Clean
  Your TV's rules: nothing else on the TV changes, no factory packages, ADB closed at the end.
- **Fits a debloated TV:** it needs no Google services or stock launcher, and it works on
  firmware that blocks boot broadcasts (see [How it starts at power-on](#how-it-starts-at-power-on)).
- **Checks with AirPlay Status:** the Clean Your TV add-on
  [AirPlay Status](https://github.com/Gathin23/cleanyourtv/tree/main/addons/airplay-status) shows how the
  network sees the TV.

It is a separate app, so it also works on any other Android TV home screen, where it is an ordinary app.

## What works

Tested on a TCL BeyondTV2 (Android TV 9, Realtek, armeabi-v7a) with an iPhone on iOS 27:

| | |
|---|---|
| **Screen mirroring** | H.264 at 30 fps with no dropped frames, about 130 ms from the phone to the screen. H.265 when the TV has a decoder for it. |
| **Lip sync** | Sound stays within 20–35 ms of the picture for the whole session. |
| **Apple Music and other audio** | AirPlay audio (ALAC) plays through the TV, with volume from the phone. |
| **Seamless** | Starts at power-on (about 30 s after the TV starts), the picture opens by itself, stopping on the phone goes back to Home. |
| **Name** | The TV's brand plus AirPlay, for example "TCL AirPlay". |

What it does not do yet: AirPlay video casting from apps (the "AirPlay" button in a video player that sends a
URL rather than the screen), photos, and arm64-only devices (the build is armeabi-v7a, which arm64 TVs also run).

## Install

You need a computer with `adb`, and ADB switched on on the TV, which is how Clean Your TV works too.

```bash
./install.sh <tv ip>                  # builds the release APK and installs it
./install.sh <tv ip> app-release.apk  # or install an APK from the Releases page
```

The script sends the APK in 128 KB pieces and checks it with SHA-256 (some TVs, TCL among them, stall on bigger
ADB pushes), installs it, and switches on the power-on start described below. Then pick the TV in Screen
Mirroring on your iPhone, iPad or Mac.

**When you are done, switch Network/ADB debugging off on the TV again.** The receiver does not need it.

### Rename the receiver

```bash
adb shell run-as com.arcwise.airplay sh -c 'echo -n "Living Room" > files/airplay_name'
```

`run-as` needs a debug build; with a release build, rebuild with your own default in `defaultName()` in
`AirPlayService.java`. The name is read when the receiver starts, so restart the TV afterwards.

## How it starts at power-on

Android lets an app start at boot through the `BOOT_COMPLETED` broadcast, and the app listens for it. Many TV
firmwares, TCL's among them, drop that broadcast for apps that did not come with the TV. So the app also has an
accessibility service, **StartAtPowerOn**, whose only job is to start the receiver when the system binds it at
boot. It asks for no events, reads no screen content and filters no keys
([`res/xml/start_service.xml`](app/src/main/res/xml/start_service.xml)). `install.sh` switches it on with
`settings put secure enabled_accessibility_services`, keeping any service already in that list. You can switch
it off in Settings → Accessibility; the receiver then starts when you open the app.

A persisted JobScheduler job is the safety net: if the receiver is ever not running, the system restarts it
within 15 to 30 minutes.

Do not force-stop the app (Settings → Apps → Force stop, or `am force-stop`): on Android 9 that also switches its
accessibility service off, so it no longer starts at power-on until you run `install.sh` again.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | The receiver itself: it listens on the home network for iPhones and Macs. It opens no connection to the internet. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS` | Keeps the receiver running in the background, with a quiet notification. |
| `RECEIVE_BOOT_COMPLETED` | Starts at power-on where the firmware delivers the broadcast. |
| `SYSTEM_ALERT_WINDOW` | Brings the picture up over the app you are in when a session starts. |
| `BIND_ACCESSIBILITY_SERVICE` (on StartAtPowerOn) | Power-on start on firmware that drops `BOOT_COMPLETED`, as above. |
| `BIND_JOB_SERVICE` (on KeepAliveJob) | The restart safety net. |

Nothing is sent anywhere: no accounts, no telemetry, no ads, no update checks. It is only reachable from your
own network, like an Apple TV.

## Build

JDK 17, the Android SDK (platform 34) with NDK 26 and CMake 3.22.1.

```bash
./gradlew assembleRelease
```

The first build compiles OpenSSL 3.3.2 from source (`deps/build_openssl.sh`, a few minutes). No prebuilt
libraries are shipped. Release builds are signed with the key named in `~/.gradle/airplay-keystore.properties`
(`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) when that file exists, and with the debug key
otherwise.

## Troubleshooting

| Look at | Command |
|---|---|
| Is it running and advertised? | `adb logcat -s AirPlay AirPlayBoot` |
| Picture: frame rate, decode time, delay | `adb logcat -s VideoStats` (every 5 s) |
| Lip sync | `adb logcat -s AVSync` |
| Sound: queue, underruns | `adb logcat -s AudioSink` |

- **The TV is not in the list:** the phone and TV must be on the same network, and guest Wi-Fi or some mesh
  systems block the mDNS announcements AirPlay relies on. The [AirPlay Status](https://github.com/Gathin23/cleanyourtv/tree/main/addons/airplay-status)
  add-on shows how the network sees the TV.
- **The TV shows up twice ("TCL AirPlay (2)") after a reinstall:** the old announcement is still cached on the
  network; it is gone after the TV restarts.

## What changed from the upstream port

This app started as [gzhanlei/uxplay-android](https://github.com/gzhanlei/uxplay-android), a port of
[UxPlay](https://github.com/FDH2/UxPlay) to Android. Changes:

- **Mirroring with iOS and macOS 26/27:** the features advertised over mDNS now match the ones the receiver
  reports, which fixed a black screen; the upstream UxPlay fix for iOS 27's teardown, so stopping on the phone
  ends the session.
- **Lower latency:** the stream's SPS gets `max_num_reorder_frames = 0` (`SpsFix.java`), so the hardware decoder
  shows each frame as it arrives instead of holding a full buffer (about 290 ms down to 130 ms on Realtek).
- **Lip sync** that adjusts only the sound and never holds picture frames back (holding them stalls some
  decoders).
- **ALAC audio** (Apple Music, audio-only AirPlay) with Apple's open-source decoder.
- **Seamless start and stop:** power-on start on TCL, the picture opens even after the stream started, back to
  Home at the end.
- English interface and logs, the TV's brand in the name, OpenSSL built from source.

## Licence

GPL-3.0, inherited from UxPlay: see [LICENSE](LICENSE). Components: UxPlay (GPL-3.0, including playfair;
llhttp MIT), libplist 2.4.0 (LGPL-2.1), OpenSSL 3.3.2 (Apache-2.0, built from source), Apple ALAC decoder
(Apache-2.0, `app/src/main/cpp/alac/`).

AirPlay, iPhone, iPad, Mac and Apple TV are trademarks of Apple Inc. This project is not made by, endorsed by
or affiliated with Apple, nor with the Clean Your TV project, which it is built to work with.
