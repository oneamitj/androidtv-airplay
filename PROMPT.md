# Install prompt

Paste this into your coding agent (Claude Code, Codex, Gemini CLI, Cursor and the like) on a computer on the
same network as the TV. It works the way [Clean Your TV](https://github.com/Gathin23/cleanyourtv)'s prompt
does, and fits after it: if you cleaned the TV with Clean Your TV, ADB is already set up.

---

```text
Install Android TV AirPlay (https://github.com/oneamitj/androidtv-airplay) on my Android TV, so my iPhone,
iPad and Mac can mirror to it and play music to it like an Apple TV. Work on the real TV over ADB and follow
these rules exactly.

Rules:
- Change nothing on the TV except installing this one app (com.arcwise.airplay) and switching on its own
  start service. Do not disable, uninstall or change any other app or setting. Never start a factory or test
  package (com.cvte.tv.hkcfac, mediatek.factorymenu.ui and the like), not even to look.
- No root, nothing flashed. Do not lower the app's minSdk or hand me an APK built anywhere but here or the
  project's Releases page.
- Never put my TV's IP address, Wi-Fi name, serial or account in anything you publish.
- If the TV refuses something (the install fails verification, ADB drops), stop and tell me. Do not retry
  in a loop.

Steps:
1. Check the TV: ask me for its IP address if you don't have it. I switch on Developer options
   (Settings > Device Preferences > About > press OK on Build seven times) and then Network debugging or
   ADB debugging; I accept the "Allow debugging" prompt on the TV. Confirm with `adb connect <tv ip>:5555`
   and `adb shell getprop ro.build.version.sdk` that the TV runs Android 7 (SDK 24) or newer, and
   `adb shell getprop ro.product.cpu.abilist` that it lists armeabi-v7a. Tell me the model and Android
   version (only those, from getprop).
2. Get the app. Either download the latest androidtv-airplay-<version>.apk and its .sha256 file from
   https://github.com/oneamitj/androidtv-airplay/releases and check the hash, or clone the repo and build
   it: JDK 17, Android SDK platform 34, NDK 26 and CMake 3.22.1, then `./gradlew assembleRelease`. The first
   build compiles OpenSSL from source and takes a few minutes. Ask me which I prefer; downloading is quicker.
3. Install with the repo's script: `./install.sh <tv ip> <path to the apk>` (or `./install.sh <tv ip>` to build
   and install). It pushes the APK in small pieces, which some TVs need, and switches on the app's start
   service. Do not force-stop the app afterwards: on Android 9 that switches its start service off.
4. Check it: `adb logcat -d -s AirPlay AirPlayBoot | tail -20` should show the receiver registered as
   "<brand> AirPlay". On macOS `dns-sd -B _airplay._tcp` lists it too. Ask me to open Screen Mirroring on my
   iPhone and pick the TV, and to say whether the picture and sound came through.
5. Ask me to restart the TV (or run `adb reboot`), wait a minute, and confirm in the log that it started
   at power-on.
6. If my TV runs the Clean Your TV launcher, tell me the AirPlay card will be offered on Home: I answer
   Show card once.
7. Close ADB: ask me to switch Network/ADB debugging and Wireless debugging off and to revoke USB debugging
   authorisations, then restart the TV. Check that port 5555 no longer answers (Clean Your TV's
   tools/adb-closed.py <tv ip> does this). The receiver keeps working without ADB.

Finish with a short summary: the TV model and Android version, the name it shows in AirPlay, and whether
mirroring, music and power-on start worked.
```

---

To remove it later: Settings > Apps > AirPlay > Uninstall, or `adb uninstall com.arcwise.airplay`.
