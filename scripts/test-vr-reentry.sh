#!/bin/sh
# Run against a connected Quest with the debug APK installed. An unmatched
# Emby URI closes playback after XR initialization, without network access.
set -eu
pkg=space.vrplayer
incomplete() {
    echo "INCOMPLETE $1. Check that the headset is awake and no Guardian dialog is blocking launch."
    exit 2
}

adb shell am start -S -n "$pkg/.MainActivity" >/dev/null
for i in $(seq 1 40); do
    sleep 0.25
    pid=$(adb shell pidof "$pkg" | tr -d '\r')
    if [ -n "$pid" ]; then break; fi
done
[ -n "$pid" ] || incomplete "app did not start"
echo "VR re-entry test pid=$pid"
for attempt in 1 2 3; do
    # Allow the Quest shell to finish its transition back to the panel.
    sleep 2
    since=$(adb shell date '+%m-%d\ %H:%M:%S.%3N' | tr -d '\r')
    adb shell am start -n "$pkg/.immersive.ImmersiveActivity" -a android.intent.action.MAIN \
        -c com.oculus.intent.category.VR --es video_uri file:///missing-vr-test.mp4 --ez emby true >/dev/null
    for i in $(seq 1 40); do
        sleep 0.25
        logs=$(adb logcat -d -T "$since" --pid="$pid" -s vrplayer:I libc:F ImmersiveActivity:I)
        if echo "$logs" | grep -q 'Fatal signal' || [ "$(adb shell pidof "$pkg" | tr -d '\r')" != "$pid" ]; then
            echo "FAIL attempt $attempt, process terminated"
            adb logcat -b crash -d -T "$since" | grep -E 'Fatal signal|Abort message|NativeBridge.create' | cut -c1-175 || true
            exit 1
        fi
        if echo "$logs" | grep -q 'render thread exited'; then break; fi
    done
    if echo "$logs" | grep -q 'XR_ERROR_SESSION_NOT_RUNNING'; then
        echo "FAIL attempt $attempt, ended an inactive session"
        exit 1
    fi
    for mark in 'xrCreateInstance ok' 'xrCreateSession ok' 'OES texId=[1-9]' 'render thread exited'; do
        if ! echo "$logs" | grep -q "$mark"; then
            incomplete "attempt $attempt, missing $mark"
        fi
    done
    echo "Pass $attempt, created and destroyed VR session"
done
