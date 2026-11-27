# Test fixtures

Tiny synthetic files (FFmpeg test sources, no third-party content). Regenerate with:

```sh
ffmpeg -f lavfi -i testsrc=size=64x48:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 4 \
  -c:v libx264 -bf 2 -g 25 -keyint_min 25 -sc_threshold 0 -pix_fmt yuv420p -c:a aac -b:a 32k \
  h264_bframes_aac.mp4
ffmpeg -f lavfi -i testsrc=size=64x48:rate=30 -t 3 \
  -c:v libx265 -x265-params keyint=30:min-keyint=30:scenecut=0:bframes=3 -tag:v hvc1 -pix_fmt yuv420p \
  hevc_bframes.mp4
```

Expected keyframe times: `ffprobe -select_streams v:0 -show_frames -show_entries frame=pts_time,key_frame -of csv=p=0 <file>`.
