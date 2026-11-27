# Kerf

A simple, fast Android video cutter that cuts **without re-encoding**.

Cuts are placed at keyframes, so the output is a stream copy of the source: no quality
loss, and an export takes seconds instead of minutes.

> Status: early development. Nothing is usable yet.

## Features (planned for v1)

- Open a video from the system picker or via share
- Preview with smooth scrubbing and frame-exact positioning
- Timeline with keyframe ticks and a thumbnail strip
- Set in/out points – the start snaps to keyframes, the end can be any frame
- Remove parts of a video, concatenate videos with identical stream parameters
- Preview the result, then export as MP4 via stream copy

Not planned: effects, filters, transitions, text, music, or format conversion.
Kerf is a cutter, not a creative editor.

## Building

Requirements: JDK 21 and an Android SDK with `platforms;android-37.2`.

```sh
cp .env.sample .env      # then set JAVA_HOME and ANDROID_HOME for your machine
./gw assembleDebug       # ./gw = ./gradlew with .env loaded
```

| Command                                                   | Does                          |
|-----------------------------------------------------------|-------------------------------|
| `./gw assembleDebug`                                      | Build the debug APK           |
| `./gw installDebug`                                       | Install it (`….kerf.debug`)   |
| `./gw test`                                               | All unit tests                |
| `./gw :core:mp4:test --tests '*KeyframeIndexTest'`        | One test class                |
| `./gw ktlintCheck detekt`                                 | Lint                          |
| `./gw connectedAndroidTest`                               | Instrumented tests on device  |

## Project layout

| Module       | Contents                                                        |
|--------------|-----------------------------------------------------------------|
| `app`        | Android app: Compose UI, player, export, billing                |
| `core:mp4`   | MP4 box parser and keyframe index (pure Kotlin/JVM)             |
| `core:edit`  | Edit model: segments, keyframe snapping, undo/redo (pure JVM)   |

The `core` modules have no Android dependencies and are tested on the host.

## License

Not decided yet. All rights reserved until a license is added.
