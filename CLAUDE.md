# Kerf – Lossless Video Cutter for Android

Kerf is a simple, fast Android video editor that cuts **without re-encoding**.
Core idea: cuts happen at keyframes (I-frames), so the output is a stream copy –
no quality loss, export runs in seconds.

## Product scope

### MVP (v1)
- Open a video (system picker / share intent)
- Preview with smooth scrubbing and frame-exact positioning
- Timeline with keyframe ticks and thumbnail strip
- Set in/out points; **start snaps to keyframes**, end can be at any frame
- Remove parts of a video (keep/remove segments)
- Concatenate videos with identical stream parameters
- Preview the edit result before export
- Export via stream copy (no re-encode), in the source's container: MP4/MOV → MP4, MKV → MKV,
  WebM → WebM

### Since v1
- **Smart cut** (Pro, off by default): a start point need not be a keyframe; only the frames up
  to the next keyframe are re-encoded, the rest is stream-copied
- Track handling (choose audio and subtitle tracks when saving)

### Non-goals
- Effects, filters, transitions, text, music – Kerf is a cutter, not a creative editor
- Full re-encoding / format conversion

## Monetization

### Model: free app + one-time "Kerf Pro" in-app purchase
- **No subscription.** Kerf is an offline tool with no servers, no cloud and no ongoing
  costs. A subscription is hard to justify for that, power users (our target group)
  dislike them, and reviews for utilities with subscriptions suffer.
  Revisit only if a feature with real running costs appears (e.g. cloud processing) –
  then subscribe *that* feature only, never the core cutter.
- **No ads.** Ads slow down a "fast" app, require EU consent dialogs (GDPR/TCF) and
  third-party SDKs that conflict with a privacy-friendly, offline-only app.
- **No watermark.** Technically impossible anyway with stream copy (it would require
  re-encoding), and it contradicts the lossless promise.
- Price range: roughly €3–6 one-time. Optional: a later "supporter" tip product.

### Free vs Pro
The free version must be genuinely useful – a crippled free tier leads to bad reviews
(competitors get 1-star reviews for e.g. duration limits).

| Feature                                   | Free | Pro |
|-------------------------------------------|:----:|:---:|
| Open, preview, frame-exact positioning     |  ✓   |  ✓  |
| Single trim (one start/end), keyframe cut  |  ✓   |  ✓  |
| Export via stream copy, no length limit    |  ✓   |  ✓  |
| Remove multiple parts (multi-segment edit) |  –   |  ✓  |
| Concatenate videos                         |  –   |  ✓  |
| Smart cut                                  |  –   |  ✓  |
| Track handling (choose audio/subtitles)    |  –   |  ✓  |
| Future: batch processing, presets          |  –   |  ✓  |

Open question: alternatively allow multi-segment / concatenation in free with a small
cap (e.g. 3 exports per day) as a trial. Decide after first user feedback.

### Implementation rules
- Google Play Billing Library (latest), **one-time non-consumable** product `kerf_pro`
- No backend: entitlement comes from `queryPurchasesAsync()` on app start, cached locally
  (DataStore); app must work offline with the cached entitlement
- Always **acknowledge** purchases (otherwise Google refunds them after 3 days)
- Handle `PENDING` purchases (cash/bank payment methods) – unlock only on `PURCHASED`
- "Restore purchase" happens automatically via the Play account; still offer a visible
  "Restore" action in settings
- Gating lives in one place (`billing/Entitlement`), the UI asks `isPro` – never scatter
  checks through the code
- Locked features stay visible with a small "Pro" badge; tapping opens a short paywall
  explaining the one-time price. Never interrupt a running edit or export with a paywall.
- Debug builds: a developer toggle to fake Pro (menu; `DebugFlags.CAN_FAKE_PRO`, false in the
  `src/release` twin); Play license testers for real purchase tests (the `.debug` package gets no
  product details from Play, so the paywall shows no price there)
- Free = one kept segment; `Entitlement.allows(edit)` decides, `EditorViewModel.cut` asks it
- Note: Google keeps 15% of the first $1M/year (Play service fee)

## Privacy policy

Public page (linked from Play): https://steppicrew.github.io/android-kerf/
- Only source: `app/src/main/res/values*/privacy.xml` (all 17 languages). `scripts/privacy-page.py`
  builds `index.html` / `index.<tag>.html` (Arabic right to left); `.github/workflows/pages.yml` publishes them on every push
  to `main` that touches them. `PRIVACY.md` is generated: `./scripts/privacy-page.py --markdown PRIVACY.md`.
  **Never redirect** on the page: Play rejects a policy URL that doesn't land on the text.
- Every sentence is a claim about the shipped build – **change the text in the same commit as
  the behaviour.** It currently promises: no `INTERNET` permission (Media3 adds only
  `ACCESS_NETWORK_STATE`), no analytics/crash reporting/ads, no media permission (videos only
  via picker/share/open-with), only the 20 recent projects persisted (link, name, length, cuts;
  picker URIs keep their read permission while listed), `allowBackup="false"`, exports go to
  Movies/Kerf (or a folder the user picks) with the original's metadata (incl. location) and never change the original.
- Play Billing pulls in Google's datatransport (diagnostics upload, adds `INTERNET`): the app manifest
  removes the permission and the CCT backend. Check the release APK's permissions after dependency
  updates (`aapt2 dump xmltree ... AndroidManifest.xml`). The policy has a Kerf Pro section.

## UX principles
- One main screen: preview on top, zoomable timeline below, actions: **Keep / Remove / Export**
- Everything else goes in an overflow menu
- Two tools for one finger on the timeline (`Tool`): **Playhead** (tap/drag seeks, hold-drag
  selects) and **Cut points** (tap selects the nearest mark or cut, a drag anywhere moves the selected
  one relatively, the step buttons move it). Never guess from where a finger lands what it meant.
- A tour (`ui/Tour.kt`) starts on the first video opened and from the menu: coach marks that light up
  editor parts (`Modifier.tourTarget`) with a short text each. Texts name visible labels exactly
  (e.g. the Cut points switch); a new editor part worth explaining gets a step. Debug intents hide it
  (`--ez kerf.debug.tour true` shows it).
- The screen stays on while playing and exporting (`KeepScreenOn`)
- What the user sees is what gets cut: the UI shows only cut points the export can produce
- Never block the UI thread; export runs in the background with progress and cancel

## Tech stack
- Kotlin, Jetpack Compose (Material 3)
- Media3 ExoPlayer for preview
- Own MP4 remuxer in `core:mp4` for stream-copy export (decided 2026-11-28 instead of
  `MediaExtractor` + `MediaMuxer`, which cannot write edit lists or keep the source's metadata)
- `MediaMetadataRetriever.getScaledFrameAtTime(..., OPTION_CLOSEST_SYNC, ...)` for thumbnails
- Coroutines + Flow; ViewModel per screen
- minSdk 29, targetSdk latest stable
- No FFmpeg in v1 (APK size, licensing). Revisit only if platform APIs can't cover a case.
- Smart cut re-encodes with plain MediaCodec (decoder → Surface → encoder), not Media3 Transformer:
  the frames must be spliced into Kerf's own remuxers

## Architecture

```
core/mp4/      Pure JVM: MP4 box parser, sample tables, keyframe index (edit-list aware)
core/mkv/      Pure JVM: Matroska/WebM parser (block headers only), remux planner and writer;
               uses core:mp4's SeekableSource and RemuxSegment
core/edit/     Pure JVM: Keyframes, Edit/Segment model, validation, History (undo/redo)
app/           Android app, package de.steppicrew.kerf (debug: de.steppicrew.kerf.debug)
  ui/          Compose screens, timeline, handles, thumbnail strip
  player/      ExoPlayer wrapper, seek strategy
  media/       Android glue: content URI → core:mp4 (VideoIndexer), thumbnails
  export/      Stream-copy muxer pipeline, concatenation
  billing/     Play Billing, entitlement (isPro), paywall
```

- `core:*` are plain Kotlin/JVM modules, so the compiler keeps Android out of them; `export`
  needs Android only for file access and MediaStore; planning and writing live in `core:mp4`
- `core:mp4` reads only box headers and `stbl` tables, never `mdat`; keyframe times are mapped
  through the edit list so they equal the player's timestamps
- The edit model is the single source of truth; the player and export both derive from it

## Key technical rules

### Keyframe index
- Build on file open. Preferred: parse the MP4 `stss` box directly (fast). Fallback:
  `MediaExtractor.advance()` + `SAMPLE_FLAG_SYNC` **without** `readSampleData`
- If a track has no `stss` box, every sample is a sync sample

### Seeking
- While dragging: `SeekParameters.CLOSEST_SYNC` (instant)
- On release / frame step: `SeekParameters.EXACT`
- Provide ±1 frame and ±1 keyframe step buttons

### Edit model
- An edit is an ordered list of segments: `Segment(sourceUri, startUs, endUs)`
- `startUs` must be one of `Source.starts`: the keyframes, or with smart cut every frame from the
  first keyframe on (`Source.withSmartCut`, `Sequence.withSmartCut`); `Edit.on(source)` moves starts
  back to keyframes when smart cut is switched off (the whole undo history is mapped)
- Removing a range splits a segment; concatenating appends segments
- Undo/redo works on immutable snapshots of the segment list
- Joining (Pro): "Append video…" adds a file to a `Sequence` (core:edit), one virtual source whose
  timeline runs through all parts; each appended part starts at its first keyframe. Marks, cuts and
  undo work on the virtual source; `Sequence.real(edit)` gives the per-file segments for the result
  preview and export. Appending first plans the export (`Exporter.check`), so incompatible videos
  are refused up front. Projects save the appended parts; if one is gone, only the first reopens.
  Debug: `--es kerf.debug.append uri,...` (the emulator only grants the VIEW intent's own URI).

### Track selection (Pro)
- Save asks which audio and subtitle tracks to keep (`TrackSheet`) only if the first video has more than
  one audio track or any subtitles. `Exporter.streams` lists them (`streams()` in core:mp4/core:mkv;
  Matroska reads the header alone, `MkvParser.Frames.NONE`); both remuxers take `drop` (indices in the
  first video's track list, never the video). Without Pro the sheet shows a badge, changing a track
  opens the paywall and all are kept (`Entitlement.allowsTrackSelection`, checked in `ExportViewModel`).
- Debug: `--es kerf.debug.drop 3,4` with `kerf.debug.keep`; `--ez kerf.debug.save true` opens the sheet.

### Smart cut (Pro)
- A setting (`settings/Settings`, DataStore), switched in the menu; in effect only with Pro and if
  `HeadEncoder.check` passes for every part (H.264/HEVC, not HDR or 10-bit, an encoder for the size),
  checked on open and when switched on; otherwise the message says why and cuts stay at keyframes.
- Export: `Exporter` re-encodes each segment that starts off a keyframe up to its next keyframe (or
  its end) with `HeadEncoder` (MediaCodec, decoder → Surface → encoder; the source's profile, no
  B-frames, twice the stretch's bit rate) and hands it as `RemuxSegment.head` (`ReencodedHead`).
- Splicing (core:mp4 `SmartCut.kt`, `Remux.kt`; core:mkv `MkvRemux.kt`): the new frames take the
  source frames' exact times (their count must match, else the planner refuses) and the keyframe's
  decode delay. The sample entry / CodecPrivate stays the source's; the encoder's parameter sets go
  in-band before the first new frame, the source's again before the next copied keyframe (also after
  a segment that is all new frames). `avc3`/`hev1` are not an option: Android's MediaExtractor finds
  no video track in them. Bytes of new frames live in in-memory sources after the real ones.
- Checked: the copied part is bit-identical (`ffmpeg -f framemd5` against the original); new frames
  ≈ 45 dB PSNR from the phone's hardware encoder. ffmpeg's `-ss` is imprecise in MKV and with
  B-frames, so compare by frame hashes, not PSNR pairs.
- Debug: `--ez kerf.debug.smartcut true` (with `kerf.debug.pro true`) before `keep` / `remove`.

### Result preview
- ExoPlayer playlist of `MediaItem`s with `ClippingConfiguration`, one per segment;
  `startsAtKeyFrame` only where the segment starts at a keyframe (a smart cut start clips exactly)

### Export
- `Remuxer.plan` picks samples, `Mp4Writer` writes ftyp + moov (faststart) + kept metadata + one
  64-bit mdat, copying sample bytes with `transferTo`. Boxes are copied verbatim (stsd, tkhd,
  mdhd, hdlr, udta/meta at every level, XMP uuid); only sample tables, edts and tref are rebuilt.
- Copy samples in **decode order**. Each output track has a **single** edit list entry (the only
  form Android's own player honours), so the last segment's end is exact (the elst hides extra
  frames) while inner segment ends move to the next *clean* point (exact without B-frames, a few
  frames later with them). A keyframe with a longer decode delay gets lowered ctts, never a gap.
- Audio stays contiguous, cut at the frame nearest each boundary against the running total
  (drift < half an audio frame). Timed-metadata tracks are re-timed; hint tracks are dropped.
- Concatenation needs identical `stsd` bytes and timescales (`IncompatibleSourcesException`).
  Sources with multi-part edit lists are rejected for now.
- Runs in `export/Exports` (process-wide, one at a time) while `ExportService`, a foreground service
  (type mediaProcessing on Android 15+, dataSync before; not via `ServiceCompat`, which drops types
  newer than it knows), keeps the process alive with a progress notification and Cancel. Without a
  Kerf screen in front, the result comes as a notification (tap opens the video). A service Android
  restarts after killing the process has no export and stops at once. Notification permission is
  asked at each export start (Android stops asking after two denials); the export runs without it.
- Written straight into the target (`export/ExportTarget`), deleted on cancel or failure: by default
  a pending MediaStore entry (`IS_PENDING`, Movies/Kerf), invisible until complete; or, if the user
  chose an export folder in the menu (`Settings.exportFolder`, a persisted SAF tree URI), a hidden
  `.name.part` document renamed to a free name at the end. No temp copy doubles the disk usage. A
  folder that is gone or no longer writable fails with `ExportError.FOLDER` (no silent fallback).
- Debug builds: `--es kerf.debug.keep startUs:endUs,...` on the `am start` VIEW intent keeps those
  ranges and exports (`src/debug/.../DebugIntents.kt`; the `src/release` twin is a no-op). Use it
  to test exports on the phone, check with ffprobe, then delete the file from Movies/Kerf.

### Projects
- `project/ProjectStore`: one JSON file per recent video in `filesDir/projects` (org.json, no
  library), the last 20; saved 0.5 s after each edit/mark change and on `onStop`. Only the present
  edit is kept, not the undo history.
- A shared / opened-with URI's permission ends with the process; only picker URIs can be persisted.
  So a project also matches by display name + duration: picking the same video again restores it
  and moves the entry to the picker's URI. A saved edit that no longer fits the file is dropped.

### Matroska (MKV, WebM)
- Detected by the EBML magic (`MkvParser.isMatroska`), in `VideoIndexer` and `Exporter`. Keyframes and
  frame times come from every block header (SimpleBlock key flag, BlockGroup without
  ReferenceBlock); laced blocks are split into frames. Cues are not read. Small reads go through a
  64 KB read-ahead window in `EbmlReader` (one reused buffer; the source size is asked once,
  since `fstat` on shared storage is slow). Opening 10 min 1080p: ~0.7 s warm, release build.
- Memory: the app has a 256 MB heap and TrueHD has 1200 frames/s (4 million in an episode). Opening
  parses only the video's frames (`parse(videoOnly = true)`); export parses all, stores 20 bytes per
  frame in chunks, plans audio as runs of source frames (`RunFrames`) and the writer merges tracks
  in order, never one object per audio frame. A 55-min episode with TrueHD: 8 MB to open, 95 MB to save.
- A Matroska video's length is where its picture ends (`videoEndUs`), as the export's; the segment
  Duration may count audio running on after it. A later part with extra tracks joins; they are dropped.
- Output keeps all audio, subtitle and metadata tracks (further video tracks are dropped), copies
  Tracks, Attachments and Info verbatim (new Duration; SegmentUID and links dropped), moves
  chapters with the content and drops statistics tags (DURATION, BPS, NUMBER_OF_*, `_STATISTICS_*`).
- No edit lists in Matroska: **every** segment end, the last one too, moves to a clean point
  (exact without B-frames). Open-GOP leading frames are dropped. Clusters start at each video
  keyframe; Cues are written for them. Sizes are fixed 8-byte vints so the layout is planned first.
- Never call `ByteBuffer.position(Int)` / `limit(Int)` in core code: those overloads only exist
  from API 30; go through `Buffer` (`setPosition`/`setLimit` in `Ebml.kt`).

### Known edge cases to test
- HEVC and HDR (HLG/HDR10) phone recordings
- Variable frame rate
- Rotation metadata
- Long files (> 1 h, > 4 GB)
- Files with B-frames, files without audio, multiple audio tracks

## Conventions
- Kotlin official style; ktlint/detekt must pass
- Timestamps are always `Long` microseconds (`…Us` suffix) – never mix with ms
- No hard-coded user-facing strings; use `strings.xml` (English default)
- **17 languages ship** (as in health-connect-view): en, de, es, fr, it, pt-BR, nl, pl, tr, ru, ja, ko,
  zh-CN, zh-TW, hi, id (folder `values-in`), ar. A new or changed string goes into every `values-*`
  file, privacy text included, in the same commit: `TranslationsTest` fails a missing or stale key
  and a lost placeholder, and checks `locales_config.xml` and `localeFilters` against the folders.
  Play has 18 listings (Spanish twice: es-ES "vídeo", es-419 "video"); each release needs
  `release-notes/<locale>/default.txt` in all 18 (≤ 500 chars). Titles ≤ 30, short descriptions ≤ 80.
  Register: German *du* (as so far); informal *tú*, *tu*, *você*, *je*; formal *vous*, *вы*, *siz*,
  *आप*, *Anda*; polite Japanese and Korean. Terms: keyframe = fotograma clave, image clé,
  fotogramma chiave, quadro-chave, klatka kluczowa, anahtar kare, ключевой кадр, キーフレーム, 키프레임,
  关键帧, 關鍵影格, कीफ़्रेम, الإطار الرئيسي.
- Arabic is right to left, but **time runs left to right**: the timeline, the times under it, the
  in/out buttons and the transport row sit in `Ltr { }` (EditorScreen); text and switches follow the
  language.
- Keep dependencies minimal; ask before adding new libraries

## Commands
`./gw` is `./gradlew` with `.env` loaded (JDK 21, SDK path; see `.env.sample`). Use it, not
`./gradlew` directly – the system default JDK is too new for AGP.

```
./gw assembleDebug                                   # build
./gw test                                            # all unit tests
./gw :core:mp4:test --tests '*KeyframeIndexTest'     # one test class
./gw connectedAndroidTest                            # instrumented tests (device/emulator)
./gw ktlintCheck detekt :app:lintDebug               # lint (ktlintFormat fixes style)
```

MP4 test fixtures live in `core/mp4/src/test/resources`, Matroska ones in `core/mkv/src/test/resources`
(FFmpeg and mkvmerge commands in their READMEs).

## Release and secrets
- `.env` (gitignored, template `.env.sample`) holds the upload keystore path/alias/password and
  the Play service account path. Both files live in `~/.android-keys/`, never in the repo.
  Never print or commit their contents; pass passwords to tools via env vars
  (`keytool -storepass:env`), never argv.
- `./scripts/check-keystore.sh` before a release: without a keystore the release build silently
  falls back to debug signing (so fresh clones build), which Play rejects.
- `./gw bundleRelease` builds the signed AAB; `./gw publishReleaseBundle` uploads it with
  gradle-play-publisher to the **internal** track (`-Pplay.track=…` to change).
  `versionCode` must increase for every upload.
- The repo is public: commit as `steppicrew <kerf@steppicrew.de>` (set repo-locally), never with
  a real name, personal email or absolute `/home/...` paths.

## Testing
- Unit tests for the keyframe parser, edit model and segment math
- Instrumented tests for export with sample files in `androidTest/assets`
  (H.264, HEVC, HDR, VFR, B-frames)
- Verify exported files: duration, frame count, A/V sync, and that they play in
  ExoPlayer, the system gallery and VLC
