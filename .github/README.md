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

## Features (`v0.6.5-odin2` — AYN Odin 2 Pro Edition)

- **Pure-Rust Computer Vision Tracking (`rust/gh-android-jni`):** Reuses upstream `gh-core`, `gh-cv`, and `gh-net` compiled directly to `arm64-v8a` (`libgenshin_cv.so`) using **`rustls`** (zero OpenSSL, zero OpenCV C++ DLLs, zero Windows code).
- **Lightweight ~10 FPS Screen Capture (`MediaProjection`, API 33):** Captures only the calibrated top-left minimap square (`75, 20, 270×270` on `1920×1080`) and passes pixels zero-copy into Rust via `AndroidBitmap_lockPixels`.
- **Full-Screen Map (`M`) Auto-Sync:** When you open the in-game map (View/Map button), checks the full screen at ~1.5 FPS using an Android-scaled zoom slider & blue player arrow detector + upstream `locate_view_with_sift_fallback` (with submap head-to-head challenge for Chasm / Enkanomiya / Remuria / Sacred Mountain / Temple of Space / Nod-Krai), locking on in ~100–170 ms and flashing the edge pill green (`✓ SYNCED`).
- **On-Device HoYoLAB Map, Submap & Pin Data:** Downloads official public HoYoLAB map metadata, terrain rasters, HD color `.webp` tiles, pin locations (auto-syncing Teyvat plus any submap you enter), underground cave overlays, and pin guide notes/community screenshots straight to `/sdcard/Android/data/com.genshinhelper.odin/files/`.
- **Three Separate, Draggable Floating Overlays (`FLAG_NOT_FOCUSABLE`):**
  - **Small Map:** Hardware-accelerated native Android `Canvas` radar with HD terrain tiles, **Underground Cave Map Layer PNGs** + floor cycle (`⇅`), **Farming Route Polylines**, live player arrow + camera FOV cone, customizable searchable Pin Picker, zoom `-`/`+`, and tap-to-select pins.
  - **360° Directional Compass Bar:** Slim 1-line floating Mini-HUD showing a live camera-relative directional arrow, distance, elevation badge (`▲`/`▼`), route step, and **Target Lock** (`🔒`).
  - **Mini Guide:** Resizable, collapsible card showing target pin name, distance/bearing, **Multi-Tip Community Comments & Photos (`Tip 1/N`)**, `✓ Done`, and `Next ›`.
  - **Smart Auto-Hide & Safe Placement:** All windows stay clamped outside the top-left minimap box and automatically hide during **cutscenes, dialogue, menus, loading screens, full-screen map (`○ AUTO`), and Domains / Spiral Abyss / Teapot (`○ DOM`)**.
- **Farming Routes (`.ghroute.json` + 1-Click TSP Auto-Route):** Import PC Genshin-Helper `.ghroute.json` files or tap **`Auto-Route Nearby`** to generate an optimized Travelling Salesman (`gh-core::tsp_route`) path with proximity auto-advance and off-route **Detour** support.
- **Burst-Free Gamepad Hotkeys (`Y` Untouched!) — Odin 2 Paddles & Standard Controller Chords:** Passive key-only Android Accessibility Service (`canRetrieveWindowContent="false"`, `canPerformGestures="false"`):
  - **AYN Odin 2 Pro Back Paddles:** `M1` (`BUTTON_C`) = Mark Done, `M2` (`BUTTON_Z`) = Next Pin / Route Stop.
  - **Standard Controller Chords (works on any Xbox / PlayStation / GameSir / Backbone controller):**
    - `R3 + X` = Mark pin done · `R3 + B` = Undo last mark · `R3 + RB` = Next pin / stop
    - `R3 + LB` = Target Lock (aim camera & lock/cycle) · `R3 + A` = Next guide tip / photo
    - `L3 + A` *(or `R3 + D-Pad Up/Down`)* = Cycle Underground Cave Floor · `L3 + B` = Toggle Mini Guide
    - `L3 + X` = Clear Target Lock / Detour · `L3 + RB` = Toggle Small Map · `L3 + LB` = Hide/Show all overlays
- **Two-Way HoYoLAB Cloud Sync + 1-Tap Main / Alt Profile Switcher:** Switch between two completely isolated HoYoLAB accounts (`Main` / `Alt`) with separate saved cookies and local pin caches, plus a privacy-safe rolling on-device log (`logs/session.log`).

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
