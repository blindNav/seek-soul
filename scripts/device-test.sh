#!/usr/bin/env bash
# Runs the instrumented (device) tests on a light, headless emulator, without running the machine out of memory.
#
#   scripts/device-test.sh                         all device tests
#   scripts/device-test.sh NavigationTest          one class (package dev.seeksoul is added)
#   scripts/device-test.sh DataTest#comparesVersions NavigationTest
#   scripts/device-test.sh --keep ...              leave the test emulator running for the next run
#   scripts/device-test.sh --window ...            show the emulator window (for watching UI tests)
#   scripts/device-test.sh --light ...             always use the test emulator, not another connected device
#   scripts/device-test.sh --recreate              rebuild the test emulator from scratch, then run
#   scripts/device-test.sh --force ...             run even when free memory looks too low
#
# Device: $ANDROID_SERIAL if set, else a running seeksoul_test, else (unless --light) a connected phone or
# another seeksoul emulator. Emulators of other projects are never used. Otherwise the script creates (once)
# and boots seeksoul_test from its snapshot: 720x1280, 2 cores, no audio, camera or extra sensors, software
# GPU, no window. An emulator the script started is shut down afterwards unless --keep.
#
# Memory: before starting, the script checks free memory (MemAvailable) and refuses to run, listing the
# biggest processes, if the emulator plus Gradle would not fit. During the run it watches free memory and
# stops the run (and its own emulator) before the system has to kill programs. It prints the lowest free
# memory seen.
#
# Environment overrides: ANDROID_HOME, JAVA_HOME, SEEKSOUL_TEST_AVD (seeksoul_test), SEEKSOUL_TEST_IMAGE
# ("system-images;android-36;google_apis;x86_64"), SEEKSOUL_TEST_RAM_MB (2048), SEEKSOUL_TEST_CORES (2),
# SEEKSOUL_TEST_RESERVE_MB (memory to leave for everything else, 2048), SEEKSOUL_TEST_ABORT_MB (stop the run
# below this much free memory, 768).
set -euo pipefail

cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
AVD="${SEEKSOUL_TEST_AVD:-seeksoul_test}"
IMAGE="${SEEKSOUL_TEST_IMAGE:-system-images;android-36;google_apis;x86_64}"
RAM_MB="${SEEKSOUL_TEST_RAM_MB:-2048}"
CORES="${SEEKSOUL_TEST_CORES:-2}"
RESERVE_MB="${SEEKSOUL_TEST_RESERVE_MB:-2048}"
ABORT_MB="${SEEKSOUL_TEST_ABORT_MB:-768}"
# Measured here with the Android 36 image: the emulator process uses about 3.9 GB (its 2 GB guest plus ~1.9 GB
# for the emulator and software GPU). Asking for less guest RAM made no difference: the image still got 2.4 GB.
# The Gradle daemon used about 1 GB on these runs; 2.5 GB leaves room for a cold build.
EMU_OVERHEAD_MB=1900
GRADLE_MB=2500
BOOT_TIMEOUT=420

ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
AVDMANAGER="$(ls -d "$SDK"/cmdline-tools/*/bin/avdmanager 2>/dev/null | sort -V | tail -1 || true)"

keep=false
force=false
window=false
recreate=false
light=false
tests=()
for a in "$@"; do
    case "$a" in
        --keep) keep=true ;;
        --stop) ;; # the default now; kept so older commands still work
        --force) force=true ;;
        --window) window=true ;;
        --recreate) recreate=true ;;
        --light) light=true ;;
        -h|--help) sed -n '2,26p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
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
# A phone, or an emulator of this project (AVD name starting with "seeksoul"). Other projects' emulators are skipped.
own_device() {
    online_devices | while read -r s; do
        if [[ "$s" != emulator-* ]]; then echo "$s"; elif [[ "$(avd_name "$s")" == seeksoul* ]]; then echo "$s"; fi
    done | head -1 || true
}

mem_available_mb() { awk '/^MemAvailable:/ { print int($2 / 1024) }' /proc/meminfo; }
gradle_daemon_running() { pgrep -u "$(id -u)" -f 'GradleDaemon' >/dev/null 2>&1; }
top_memory() {
    echo "Biggest processes:" >&2
    ps -eo rss,comm --sort=-rss | awk 'NR > 1 && NR <= 9 { printf "  %6.1f GB  %s\n", $1 / 1048576, $2 }' >&2
}

# Refuses to go on when [needed] MB plus the reserve doesn't fit in free memory.
check_memory() {
    local needed=$1 what=$2 avail
    avail=$(mem_available_mb)
    if [ $((needed + RESERVE_MB)) -gt "$avail" ]; then
        printf 'Not enough free memory for %s: %s MB free, need about %s MB plus %s MB reserve.\n' \
            "$what" "$avail" "$needed" "$RESERVE_MB" >&2
        top_memory
        if $force; then echo "Continuing anyway (--force)." >&2; else
            die "Close something (other emulators, IDE builds), or pass --force"
        fi
    fi
}

# PIDs of this AVD's emulator processes (also while it is still starting or saving its snapshot).
avd_pids() { pgrep -u "$(id -u)" -f "qemu-system.* -avd $AVD( |\$)" || true; }

# Waits for this AVD's emulator to exit, so two copies never run at once (memory, snapshot).
wait_avd_exit() {
    local i
    for i in $(seq 1 60); do [ -z "$(avd_pids)" ] && return 0; sleep 1; done
    echo "warning: $AVD is still running after 60 s" >&2
}

started_serial=""
emu_pid=""
cleanup() {
    [ -n "${watch_pid:-}" ] && kill "$watch_pid" 2>/dev/null || true
    if [ -n "$emu_pid" ] && ! $keep; then
        say "Stopping $AVD (saving its snapshot)"
        if [ -n "$started_serial" ]; then "$ADB" -s "$started_serial" emu kill >/dev/null 2>&1 || true
        else kill "$emu_pid" 2>/dev/null || true; fi
        wait_avd_exit
    fi
}
trap cleanup EXIT

if $recreate; then
    "$ADB" devices | awk 'NR > 1 && $1 ~ /^emulator-/ { print $1 }' | while read -r s; do
        [ "$(avd_name "$s")" = "$AVD" ] && "$ADB" -s "$s" emu kill >/dev/null || true
    done
    wait_avd_exit
    create_avd
fi

gradle_mb=$GRADLE_MB
gradle_daemon_running && gradle_mb=500

if [ -n "${ANDROID_SERIAL:-}" ]; then
    online_devices | grep -qx "$ANDROID_SERIAL" || die "ANDROID_SERIAL=$ANDROID_SERIAL is not connected"
    serial="$ANDROID_SERIAL"
else
    serial="$(running_test_avd)"
    if [ -z "$serial" ] && ! $light; then serial="$(own_device)"; fi
fi

if [ -n "$serial" ]; then
    say "Using connected device $serial"
    check_memory "$gradle_mb" "the Gradle build"
else
    check_memory $((RAM_MB + EMU_OVERHEAD_MB + gradle_mb)) "the test emulator and the Gradle build"
    [ -f "$avd_dir/config.ini" ] || create_avd
    # A previous run may still be shutting it down.
    if [ -n "$(avd_pids)" ]; then say "Waiting for the previous $AVD to exit"; wait_avd_exit; fi
    log="${TMPDIR:-/tmp}/seeksoul-emulator.log"
    flags=(-avd "$AVD" -memory "$RAM_MB" -cores "$CORES" -no-audio -no-boot-anim -gpu swiftshader_indirect
           -camera-back none -camera-front none -netdelay none -netspeed full)
    $window || flags+=(-no-window)
    say "Starting $AVD (log: $log)"
    nohup "$EMULATOR" "${flags[@]}" >"$log" 2>&1 &
    emu_pid=$!

    deadline=$((SECONDS + BOOT_TIMEOUT))
    while :; do
        kill -0 "$emu_pid" 2>/dev/null || { tail -20 "$log" >&2; die "Emulator exited during boot"; }
        serial="$(running_test_avd)"
        if [ -n "$serial" ]; then
            started_serial="$serial"
            [ "$("$ADB" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ] && break
        fi
        [ $SECONDS -lt $deadline ] || die "Emulator did not finish booting in ${BOOT_TIMEOUT}s (see $log)"
        sleep 3
    done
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

# Watch free memory while Gradle runs: record the lowest value, and stop the run before the kernel starts
# killing programs (it picked the desktop app last time).
low_file="$(mktemp)"
mem_available_mb > "$low_file"
ANDROID_SERIAL="$serial" ./gradlew "${args[@]}" &
gradle_pid=$!
(
    while kill -0 "$gradle_pid" 2>/dev/null; do
        m=$(mem_available_mb)
        [ "$m" -lt "$(cat "$low_file")" ] && echo "$m" > "$low_file"
        if [ "$m" -lt "$ABORT_MB" ]; then
            printf '\nerror: free memory fell to %s MB: stopping the test run\n' "$m" >&2
            top_memory
            pkill -TERM -P "$gradle_pid" 2>/dev/null || true
            kill -TERM "$gradle_pid" 2>/dev/null || true
            [ -n "$started_serial" ] && "$ADB" -s "$started_serial" emu kill >/dev/null 2>&1
            exit 0
        fi
        sleep 1
    done
) &
watch_pid=$!

status=0
wait "$gradle_pid" || status=$?
kill "$watch_pid" 2>/dev/null || true
watch_pid=""

say "Lowest free memory during the run: $(cat "$low_file") MB (now $(mem_available_mb) MB)"
rm -f "$low_file"
[ $status -eq 0 ] || echo "Report: app/build/reports/androidTests/connected/debug/index.html" >&2
if $keep && [ -n "$started_serial" ]; then
    echo "The emulator keeps running (--keep). Stop it with: $ADB -s $started_serial emu kill"
fi
exit $status
