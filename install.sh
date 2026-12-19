#!/bin/bash
# Build Android TV AirPlay and install it on a TV over ADB, then switch on its power-on start.
#
# Usage:  ./install.sh <tv ip>            build a release APK and install it
#         ./install.sh <tv ip> app.apk    install an APK you already have
#
# Needs: adb, and for building JDK 17 plus the Android SDK with NDK 26 and CMake 3.22.1.
# The APK goes over in 128 KB pieces and is checked with sha256, because some TVs
# (TCL BeyondTV among them) stall on bigger ADB pushes.
set -euo pipefail
cd "$(dirname "$0")"
TV="${1:?usage: ./install.sh <tv ip> [app.apk]}"
case "$TV" in *:*) ;; *) TV="$TV:5555" ;; esac
APK="${2:-}"
PKG=com.arcwise.airplay
TMP=/data/local/tmp

if [ -z "$APK" ]; then
  ./gradlew --no-daemon -q assembleRelease
  APK=app/build/outputs/apk/release/app-release.apk
fi
[ -f "$APK" ] || { echo "no APK at $APK"; exit 1; }

adb connect "$TV" >/dev/null
A() { adb -s "$TV" "$@"; }
A get-state >/dev/null || { echo "TV $TV is not reachable over ADB (accept the prompt on the TV, then run again)"; exit 1; }

SUM=$(shasum -a 256 "$APK" | cut -d' ' -f1)
PARTS=$(mktemp -d)
trap 'rm -rf "$PARTS"' EXIT
split -b 128000 "$APK" "$PARTS/p_"
A shell "rm -f $TMP/p_* $TMP/airplay.apk"
for f in "$PARTS"/p_*; do
  A push "$f" "$TMP/$(basename "$f")" >/dev/null 2>&1 || { echo "push failed: $(basename "$f")"; exit 1; }
done
GOT=$(A shell "cd $TMP && cat p_* > airplay.apk && rm -f p_* && sha256sum airplay.apk" | cut -d' ' -f1)
[ "$GOT" = "$SUM" ] || { echo "checksum mismatch on the TV: $GOT vs $SUM"; exit 1; }
A shell "pm install -r $TMP/airplay.apk; rm -f $TMP/airplay.apk"

# Start at power-on. Many TV firmwares (TCL among them) drop BOOT_COMPLETED for apps that did not
# come with the TV, so the app also ships an accessibility service that does nothing but start the
# receiver when the system binds it at boot. It reads no screen content and filters no keys.
# Existing services are kept: ours is appended to the list.
SVC="$PKG/.StartAtPowerOn"
CUR=$(A shell settings get secure enabled_accessibility_services | tr -d '\r')
case "$CUR" in
  *"$SVC"*) ;;
  ""|null) A shell settings put secure enabled_accessibility_services "$SVC" ;;
  *) A shell settings put secure enabled_accessibility_services "$CUR:$SVC" ;;
esac
A shell settings put secure accessibility_enabled 1
# Lets the receiver bring its screen up over other apps when a session starts.
A shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow || true
# No force-stop here: on Android 9 that also switches the accessibility service off. Enabling it above,
# or the package update, makes the system bind it, and it starts the receiver.

echo "installed $SUM"
echo "Your TV now shows up in Screen Mirroring on iPhone, iPad and Mac."
echo "When you are done, switch Network/ADB debugging off on the TV again."
