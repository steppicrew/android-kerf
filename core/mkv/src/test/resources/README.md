# Test fixtures

Tiny synthetic files (FFmpeg test sources, no third-party content). Regenerate with:

```sh
printf '1\n00:00:00,500 --> 00:00:01,500\nOne\n\n2\n00:00:02,200 --> 00:00:03,200\nTwo\n' > subs.srt
printf ';FFMETADATA1\ntitle=Kerf test\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=2000\ntitle=First\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=2000\nEND=4000\ntitle=Second\n' > meta.txt
ffmpeg -f lavfi -i testsrc=size=64x48:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -i subs.srt -i meta.txt \
  -map 0 -map 1 -map 2 -map_metadata 3 -map_chapters 3 -t 4 \
  -c:v libx264 -bf 2 -g 25 -keyint_min 25 -sc_threshold 0 -pix_fmt yuv420p -c:a aac -b:a 32k -c:s srt \
  h264_bframes_aac_subs.mkv
mkvmerge -o h264_mkvmerge.mkv h264_bframes_aac_subs.mkv          # statistics tags, Cues, BlockGroups
ffmpeg -f lavfi -i testsrc=size=64x48:rate=25 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 3 \
  -c:v libx264 -g 25 -pix_fmt yuv420p -c:a libvorbis -q:a 0 v.mkv
mkvmerge -o vorbis_laced.mkv v.mkv                                 # Xiph-laced Vorbis blocks
ffmpeg -f lavfi -i testsrc=size=64x48:rate=30 -f lavfi -i sine=frequency=440:sample_rate=48000 -t 3 \
  -c:v libvpx-vp9 -g 30 -b:v 50k -c:a libopus -b:a 24k vp9_opus.webm
```

Expected keyframe times: `ffprobe -select_streams v:0 -show_frames -show_entries frame=pts_time,key_frame -of csv=p=0 <file>`.
