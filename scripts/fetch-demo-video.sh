#!/usr/bin/env bash
# Downloads the video shown in store screenshots into build/demo (not committed: 275 MB):
# "Big Buck Bunny" (c) 2008 Blender Foundation | www.bigbuckbunny.org, CC BY 3.0. The store
# descriptions credit it; keep that line if the screenshots still show it.
# 1080p30 H.264 with B-frames, MP3 and AC-3 audio tracks: also a good real-world export test.
set -euo pipefail
cd "$(dirname "$0")/.."

URL=https://download.blender.org/demo/movies/BBB/bbb_sunflower_1080p_30fps_normal.mp4.zip
SHA256=e320fef389ec749117d0c1583945039266a40f25483881c2ff0d33207e62b362
DIR=build/demo
VIDEO=$DIR/bbb_sunflower_1080p_30fps_normal.mp4

if [ -f "$VIDEO" ]; then echo "$VIDEO"; exit 0; fi
mkdir -p "$DIR"
curl -fL --progress-bar -o "$DIR/bbb.zip" "$URL"
echo "$SHA256  $DIR/bbb.zip" | sha256sum -c --quiet
unzip -o -q "$DIR/bbb.zip" -d "$DIR"
rm "$DIR/bbb.zip"
echo "$VIDEO"
