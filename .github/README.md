# Genshin Helper — Android Fork (AYN Odin 2 Pro)

[![Android Odin 2 APK Build](https://github.com/pringleringlemandude-oss/Genshin-helper-AndoidGamepad/actions/workflows/android-build.yml/badge.svg?branch=android-odin2-v1)](https://github.com/pringleringlemandude-oss/Genshin-helper-AndoidGamepad/actions/workflows/android-build.yml)

A minimal, strictly passive **Android 13 (`arm64-v8a`)** fork of [`tuanminh26596/Genshin-helper`](https://github.com/tuanminh26596/Genshin-helper) (MIT License) tailored for the **AYN Odin 2 Pro** (`1920×1080` landscape, Snapdragon 8 Gen 2, native controller mode).

> **Account safety note:** Even though this fork is 100% passive (screen-reading only — never reads game memory, never injects touch/controller input into the game), third-party overlays technically fall outside HoYoverse's Terms of Service. Test new builds on an alternate account first.

---

## Download Latest Cloud-Built APK

1. Open the [**Actions → Android Odin 2 APK Build**](https://github.com/pringleringlemandude-oss/Genshin-helper-AndoidGamepad/actions/workflows/android-build.yml) tab.
2. Click the latest green run on `android-odin2-v1`.
3. Scroll down to **Artifacts** and download **`GenshinHelper-Odin2-arm64-v8a-apk`**.
4. Unzip to get `app-debug.apk` and install it on your AYN Odin 2 Pro (via Files app or `adb install -r app-debug.apk`).

---

## Features (AYN Odin 2 Pro Edition)

- **Pure-Rust Computer Vision Tracking (`rust/gh-android-jni`):** Reuses upstream `gh-core`, `gh-cv`, and `gh-net` compiled directly to `arm64-v8a` (`libgenshin_cv.so`) using **`rustls`** (zero OpenSSL, zero OpenCV C++ DLLs, zero Windows code).
- **Lightweight ~10 FPS Screen Capture (`MediaProjection`, API 33):** Captures only the calibrated top-left minimap square (`75, 20, 270×270` on `1920×1080`) and passes pixels zero-copy into Rust via `AndroidBitmap_lockPixels`.
- **On-Device HoYoLAB Map & Pin Data:** Downloads official public HoYoLAB map metadata, terrain rasters, HD color `.webp` tiles, pin locations, and pin guide notes/screenshots straight to `/sdcard/Android/data/com.genshinhelper.odin/files/`.
- **Two Separate, Resizable Floating Overlays (`FLAG_NOT_FOCUSABLE`):**
  - **Small Map:** Hardware-accelerated native Android `Canvas` radar with HD terrain tiles, live player arrow + camera FOV cone, category filter (`All / Oculi / Chest / Puzzles / TP`), zoom `-`/`+`, and tap-to-select pins.
  - **Mini Guide:** Collapsible card showing target pin name, distance/compass bearing, HoYoLAB notes & reference screenshot, `✓ Done`, and `Next ›`.
  - **Drag & Resize Anywhere Safely:** Drag either header to position independently, drag the `⤡` corner to resize, and tap the right-edge `● HIDE / MAP` pill to toggle visibility. Both windows are strictly clamped outside the top-left minimap crop box to prevent self-capture, and **auto-hide during cutscenes, dialogue, menus, full-screen map, and loading screens** (matching upstream's 3-frame minimap gate).
- **Gamepad Hotkeys — Both Odin 2 Paddles & Upstream Controller Chords:** Passive key-only Android Accessibility Service (`canRetrieveWindowContent="false"`, `canPerformGestures="false"`):
  - **AYN Odin 2 Pro Back Paddles:** `M1` (`BUTTON_C`) = Mark Done, `M2` (`BUTTON_Z`) = Next Pin (zero gameplay overlap).
  - **Upstream `gh-core::gamepad` Chords (works on any Xbox / PlayStation / GameSir / Backbone controller):**
    - `R3 + X` = Mark pin done · `R3 + B` = Undo last mark · `R3 + RB` = Next pin
    - `R3 + Y` = Collapse/expand Mini Guide · `L3 + RB` = Toggle Small Map · `L3 + LB` = Hide/Show all overlays
- **Two-Way HoYoLAB Cloud Sync:** Optional one-time HoYoLAB login pulls pins you already collected on PC and pushes every `M1` / `✓ Done` mark straight back to HoYoLAB Cloud.

---

## Architecture & Upstream Sync Isolation

All Android-specific code is strictly isolated so upstream PC map and CV tracking updates merge cleanly with zero conflicts:

- [`rust/gh-android-jni/`](../rust/gh-android-jni) — Standalone Rust JNI library crate (upstream `rust/Cargo.toml` and Windows/Linux crates are completely untouched).
- [`android/`](../android) — Minimal Kotlin Android 13 project (`minSdk 33`, `targetSdk 33`, `arm64-v8a`).
- [`.github/workflows/android-build.yml`](./workflows/android-build.yml) — Automated cloud APK builds on `ubuntu-latest`.

See [**`android/README.md`**](../android/README.md) for local build instructions and the step-by-step checklist for pulling future updates from [`tuanminh26596/Genshin-helper`](https://github.com/tuanminh26596/Genshin-helper).

---

## Credits & License

- Built on top of the pure-Rust CV and map engine from [**`tuanminh26596/Genshin-helper`**](https://github.com/tuanminh26596/Genshin-helper) (original PC documentation lives in [`README.md`](../README.md)).
- Licensed under the **MIT License** (see [`LICENSE`](../LICENSE)).
