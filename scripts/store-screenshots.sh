#!/usr/bin/env bash
# Takes the Play store phone screenshots on the Kerf_API36 emulator (scripts/make-avd.sh):
# 1080x2160 is exactly the 2:1 Play allows, so no cropping. Uses the debug build's test hooks
# (DebugIntents) to stage each scene, and the CC BY demo film (scripts/fetch-demo-video.sh).
#
#   ./scripts/store-screenshots.sh            # all locales
#   ./scripts/store-screenshots.sh de-DE      # one locale
#
# Run with the emulator up and no phone attached, or set ANDROID_SERIAL. On a busy machine, wait
# longer for each frame and the thumbnails: SETTLE=30 ./scripts/store-screenshots.sh
set -euo pipefail
cd "$(dirname "$0")/.."

PKG=de.steppicrew.kerf.debug
ACTIVITY=$PKG/de.steppicrew.kerf.MainActivity
LOCALES=("${@:-en-US}")
[ $# -eq 0 ] && mapfile -t LOCALES < <(ls app/src/main/play/listings)

video=$(./scripts/fetch-demo-video.sh)
./gw -q assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk >/dev/null

remote=/sdcard/Movies/kerf-demo-bbb.mp4
if ! adb shell ls "$remote" >/dev/null 2>&1; then
    adb push "$video" "$remote" >/dev/null
    adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$remote" >/dev/null
    sleep 3
fi
id=$(adb shell "content query --uri content://media/external/video/media --projection _id --where \"_display_name='kerf-demo-bbb.mp4'\"" |
    sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
[ -n "$id" ] || { echo "demo video not in MediaStore" >&2; exit 1; }
uri=content://media/external/video/media/$id

# The same film as Matroska with language-tagged audio and subtitles, for the track sheet (scene 5).
tracks=build/demo/kerf-demo-tracks.mkv
if [ ! -f "$tracks" ]; then
    for lang in eng:"Big Buck Bunny" deu:"Big Buck Bunny – ein Film der Blender Foundation" fra:"Big Buck Bunny – un film de la Blender Foundation"; do
        printf '1\n00:00:01,000 --> 00:00:05,000\n%s\n' "${lang#*:}" > "build/demo/${lang%%:*}.srt"
    done
    ffmpeg -v error -y -i "$video" -i build/demo/eng.srt -i build/demo/deu.srt -i build/demo/fra.srt \
        -map 0:v -map 0:a:0 -map 0:a:1 -map 1 -map 2 -map 3 -c copy -c:s srt \
        -metadata:s:a:0 language=eng -metadata:s:a:1 language=eng \
        -metadata:s:s:0 language=eng -metadata:s:s:1 language=deu -metadata:s:s:2 language=fra "$tracks"
fi
tracks_remote=/sdcard/Movies/kerf-demo-tracks.mkv
if ! adb shell ls "$tracks_remote" >/dev/null 2>&1; then
    adb push "$tracks" "$tracks_remote" >/dev/null
    adb shell am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://$tracks_remote" >/dev/null
    sleep 3
fi
tracks_id=$(adb shell "content query --uri content://media/external/video/media --projection _id --where \"_display_name='kerf-demo-tracks.mkv'\"" |
    sed -n 's/.*_id=\([0-9]*\).*/\1/p' | head -1)
[ -n "$tracks_id" ] || { echo "track demo video not in MediaStore" >&2; exit 1; }

# A busy emulator's own apps hit "isn't responding"; such a dialog must not land in a screenshot.
adb shell settings put global hide_error_dialogs 1

# A clean status bar: fixed clock, full battery and signal, no notification icons.
adb shell settings put global sysui_demo_allowed 1
demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" >/dev/null; }
demo enter
demo clock -e hhmm 1000
demo battery -e level 100 -e plugged false
demo network -e wifi show -e level 4 -e mobile show -e datatype none -e level 4
demo notifications -e visible false

# scene <file> <seconds to settle> [debug extras...]: open the demo video, wait until the extras
# are applied (a slow emulator needs a while to index a long video), let the frame render, capture.
# VIDEO_URI and VIDEO_TYPE open another video.
scene() {
    local file=$1 settle=${SETTLE:-$2} target=${VIDEO_URI:-$uri} type=${VIDEO_TYPE:-video/mp4}
    shift 2
    adb shell am force-stop "$PKG"
    # Each scene starts from the bare video: a saved project (e.g. a join) would carry over.
    adb shell run-as "$PKG" rm -rf files/projects
    adb logcat -c
    adb shell am start -a android.intent.action.VIEW -t "$type" -d "$target" --grant-read-uri-permission \
        -n "$ACTIVITY" "$@" >/dev/null
    timeout 120 sh -c 'until adb logcat -d -s Kerf:I | grep -q "debug scene ready"; do sleep 1; done'
    sleep "$settle"
    adb exec-out screencap -p > "$file"
    echo "$file"
}

for locale in "${LOCALES[@]}"; do
    adb shell cmd locale set-app-locales "$PKG" --locales "$locale"
    out=app/src/main/play/listings/$locale/graphics/phone-screenshots
    mkdir -p "$out"
    rm -f "$out"/*.png
    # Removed parts tinted over the thumbnails; a selection whose end is not a keyframe shows where
    # Remove would really cut (dashed); moving cut points, its end selected. Middle cuts need Pro.
    scene "$out/1.png" 10 --ez kerf.debug.pro true --es kerf.debug.remove "60000000:150000000,420000000:480000000" \
        --es kerf.debug.marks "230000000:301500000" --es kerf.debug.position 301500000 --es kerf.debug.tool cut_points
    # The result as export will write it, cuts marked on its timeline.
    scene "$out/2.png" 10 --ez kerf.debug.pro true --es kerf.debug.remove "60000000:150000000,420000000:480000000" \
        --es kerf.debug.position 200000000 --es kerf.debug.mode result
    # Saved: a short export finishes in seconds.
    scene "$out/3.png" 10 --ez kerf.debug.pro true --es kerf.debug.position 201000000 \
        --es kerf.debug.keep "200000000:215000000,320000000:330000000"
    # Two videos joined on one timeline (the demo twice), a part removed across the join.
    scene "$out/4.png" 10 --ez kerf.debug.pro true --es kerf.debug.append "$uri" \
        --es kerf.debug.remove "560000000:700000000" --es kerf.debug.position 520000000
    # Saving a video with several audio tracks and subtitles: choose which to keep.
    VIDEO_URI=content://media/external/video/media/$tracks_id VIDEO_TYPE=video/x-matroska \
        scene "$out/5.png" 10 --ez kerf.debug.pro true --es kerf.debug.position 201000000 --ez kerf.debug.save true
done

# Leave the emulator as found: no exported test videos, normal status bar, app language default.
adb shell "content query --uri content://media/external/video/media --projection _id --where \"relative_path LIKE 'Movies/Kerf%'\"" |
    sed -n 's/.*_id=\([0-9]*\).*/\1/p' | while read -r export_id; do
        # </dev/null: adb would otherwise read the loop's remaining IDs from stdin.
        adb shell content delete --uri "content://media/external/video/media/$export_id" </dev/null
    done
demo exit
adb shell cmd locale set-app-locales "$PKG" --locales ""
adb shell pm clear "$PKG" >/dev/null # drops the faked Pro and the recent projects
adb shell settings put global hide_error_dialogs 0
