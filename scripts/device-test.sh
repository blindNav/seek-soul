#!/usr/bin/env bash
# Runs the instrumented (device) tests on a light, headless emulator.
#
#   scripts/device-test.sh                         all device tests
#   scripts/device-test.sh NavigationTest          one class (package dev.seeksoul is added)
#   scripts/device-test.sh DataTest#comparesVersions NavigationTest
#   scripts/device-test.sh --stop ...              shut the emulator down afterwards
#   scripts/device-test.sh --window ...            show the emulator window (for watching UI tests)
#   scripts/device-test.sh --light ...             use the light test emulator even if another device is connected
#   scripts/device-test.sh --recreate              rebuild the test emulator from scratch, then run
#
# A running seeksoul_test emulator is used first, then any other connected phone or emulator (unless
# --light). Otherwise the script creates (once) and starts seeksoul_test: 720x1280, 2 cores, no audio,
# camera or extra sensors, software GPU, no window. It is left running so the next run skips the boot;
# quick-boot snapshots make later cold starts fast too. Your own emulators are not touched, and tests run
# only on the chosen device.
#
# Environment overrides: ANDROID_HOME, JAVA_HOME, SEEKSOUL_TEST_AVD (default seeksoul_test),
# SEEKSOUL_TEST_IMAGE (default "system-images;android-36;google_apis;x86_64"), SEEKSOUL_TEST_RAM_MB (2048),
# SEEKSOUL_TEST_CORES (2).
set -euo pipefail

cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
AVD="${SEEKSOUL_TEST_AVD:-seeksoul_test}"
IMAGE="${SEEKSOUL_TEST_IMAGE:-system-images;android-36;google_apis;x86_64}"
RAM_MB="${SEEKSOUL_TEST_RAM_MB:-2048}"
CORES="${SEEKSOUL_TEST_CORES:-2}"
BOOT_TIMEOUT=420

ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
AVDMANAGER="$(ls -d "$SDK"/cmdline-tools/*/bin/avdmanager 2>/dev/null | sort -V | tail -1 || true)"

stop=false
window=false
recreate=false
light=false
tests=()
for a in "$@"; do
    case "$a" in
        --stop) stop=true ;;
        --window) window=true ;;
        --recreate) recreate=true ;;
        --light) light=true ;;
        -h|--help) sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
        -*) echo "Unknown option $a (see --help)" >&2; exit 2 ;;
        *) tests+=("$a") ;;
    esac
done

say() { printf '\033[1m==> %s\033[0m\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

for tool in "$ADB" "$EMULATOR"; do [ -x "$tool" ] || die "$tool not found (set ANDROID_HOME)"; done

# Gradle needs a full JDK (with javac). Keep a valid JAVA_HOME, else pick the newest JDK 21 in ~/.jdks.
if [ -z "${JAVA_HOME:-}" ] || [ ! -x "$JAVA_HOME/bin/javac" ]; then
    jdk="$(ls -d "$HOME"/.jdks/*21* 2>/dev/null | sort -V | while read -r d; do [ -x "$d/bin/javac" ] && echo "$d"; done | tail -1 || true)"
    [ -n "$jdk" ] || die "No JDK with javac found: set JAVA_HOME"
    export JAVA_HOME="$jdk"
fi

# --- The light test emulator ---------------------------------------------------------------------------

avd_dir="$HOME/.android/avd/$AVD.avd"

set_cfg() { # key value: replace or append in config.ini
    local f="$avd_dir/config.ini"
    if grep -q "^$1=" "$f"; then sed -i "s|^$1=.*|$1=$2|" "$f"; else echo "$1=$2" >> "$f"; fi
}

create_avd() {
    [ -n "$AVDMANAGER" ] || die "avdmanager not found: install the Android SDK command-line tools"
    [ -d "$SDK/$(echo "$IMAGE" | tr ';' '/')" ] || die "System image $IMAGE is not installed (sdkmanager \"$IMAGE\")"
    say "Creating emulator $AVD ($IMAGE)"
    echo no | "$AVDMANAGER" create avd --force -n "$AVD" -k "$IMAGE" -d medium_phone >/dev/null
    set_cfg hw.lcd.width 720
    set_cfg hw.lcd.height 1280
    set_cfg hw.lcd.density 320
    set_cfg hw.ramSize "$RAM_MB"
    set_cfg vm.heapSize 256
    set_cfg hw.cpu.ncore "$CORES"
    set_cfg disk.dataPartition.size 4G
    set_cfg hw.gpu.enabled yes
    set_cfg hw.gpu.mode swiftshader_indirect
    set_cfg hw.audioInput no
    set_cfg hw.audioOutput no
    set_cfg hw.camera.back none
    set_cfg hw.camera.front none
    set_cfg hw.gps no
    set_cfg hw.accelerometer yes # rotation-aware code may expect it; cheap
    for s in gyroscope_uncalibrated magnetic_field magnetic_field_uncalibrated orientation pressure proximity \
             temperature humidity light heading heart_rate rgbclight wrist_tilt hinge_angle; do
        set_cfg "hw.sensors.$s" no
    done
    set_cfg hw.gyroscope no
    set_cfg hw.keyboard yes
    set_cfg showDeviceFrame no
    set_cfg skin.dynamic yes
    set_cfg skin.name 720x1280
    set_cfg skin.path _no_skin
    set_cfg fastboot.forceColdBoot no
    set_cfg fastboot.forceFastBoot yes
}

online_devices() { "$ADB" devices | awk 'NR > 1 && $2 == "device" { print $1 }'; }
avd_name() { "$ADB" -s "$1" emu avd name 2>/dev/null | head -1 | tr -d '\r'; }
running_test_avd() {
    online_devices | grep '^emulator-' | while read -r s; do [ "$(avd_name "$s")" = "$AVD" ] && echo "$s"; done | head -1 || true
}

started_serial=""
if $recreate; then
    "$ADB" devices | awk 'NR > 1 && $1 ~ /^emulator-/ { print $1 }' | while read -r s; do
        [ "$(avd_name "$s")" = "$AVD" ] && "$ADB" -s "$s" emu kill >/dev/null || true
    done
    sleep 2
    create_avd
fi

serial="$(running_test_avd)"
if [ -z "$serial" ] && ! $light; then serial="$(online_devices | head -1)"; fi
if [ -n "$serial" ]; then
    say "Using connected device $serial"
else
    [ -f "$avd_dir/config.ini" ] || create_avd
    log="${TMPDIR:-/tmp}/seeksoul-emulator.log"
    flags=(-avd "$AVD" -no-audio -no-boot-anim -gpu swiftshader_indirect -camera-back none -camera-front none
           -netdelay none -netspeed full)
    $window || flags+=(-no-window)
    say "Starting $AVD (log: $log)"
    nohup "$EMULATOR" "${flags[@]}" >"$log" 2>&1 &
    emu_pid=$!

    deadline=$((SECONDS + BOOT_TIMEOUT))
    while :; do
        kill -0 "$emu_pid" 2>/dev/null || { tail -20 "$log" >&2; die "Emulator exited during boot"; }
        serial="$(running_test_avd)"
        if [ -n "$serial" ] && [ "$("$ADB" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; then break; fi
        [ $SECONDS -lt $deadline ] || die "Emulator did not finish booting in ${BOOT_TIMEOUT}s (see $log)"
        sleep 3
    done
    started_serial="$serial"
    say "Booted $serial in ${SECONDS}s"
fi

# Animations make UI tests slow and flaky.
for s in window_animation_scale transition_animation_scale animator_duration_scale; do
    "$ADB" -s "$serial" shell settings put global "$s" 0 >/dev/null 2>&1 || true
done

# --- Run the tests ----------------------------------------------------------------------------------------

args=(:app:connectedDebugAndroidTest --console=plain)
if [ ${#tests[@]} -gt 0 ]; then
    names=()
    for t in "${tests[@]}"; do [[ "$t" == *.* ]] && names+=("$t") || names+=("dev.seeksoul.$t"); done
    args+=("-Pandroid.testInstrumentationRunnerArguments.class=$(IFS=,; echo "${names[*]}")")
    say "Running ${names[*]}"
else
    say "Running all device tests"
fi

status=0
ANDROID_SERIAL="$serial" ./gradlew "${args[@]}" || status=$?

if [ $status -ne 0 ]; then
    echo "Report: app/build/reports/androidTests/connected/debug/index.html" >&2
fi

if $stop && [ -n "$started_serial" ]; then
    say "Stopping $started_serial"
    "$ADB" -s "$started_serial" emu kill >/dev/null 2>&1 || true
elif [ -n "$started_serial" ]; then
    echo "The emulator keeps running for the next run. Stop it with: $ADB -s $started_serial emu kill"
fi
exit $status
