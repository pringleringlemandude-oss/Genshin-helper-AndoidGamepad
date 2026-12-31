# Genshin Helper — Android Fork (Handhelds, Tablets & Touch)

[![Android APK Build](https://github.com/pringleringlemandude-oss/Genshin-helper-Android/actions/workflows/android-build.yml/badge.svg?branch=android-odin2-v1)](https://github.com/pringleringlemandude-oss/Genshin-helper-Android/actions/workflows/android-build.yml)

A minimal, strictly passive **Android 13–16 (`arm64-v8a`, 16 KB page-aligned)** fork of [`tuanminh26596/Genshin-helper`](https://github.com/tuanminh26596/Genshin-helper) (MIT License, synced to upstream **`v5.16.0`**) tested on **AYN Odin 2 Pro (`1920×1080`, Android 13)** and **Samsung Galaxy Tab S9 FE (`2304×1440`, Android 16)** — supporting both **Controller mode** and **Touchscreen mode**.

> **Account safety note:** Even though this fork is 100% passive (screen-reading only — never reads game memory, never injects touch/controller input into the game), third-party overlays technically fall outside HoYoverse's Terms of Service. Test new builds on an alternate account first.

---

## Download APK

### Option 1 — Direct Download (Recommended, No GitHub Login Needed)
1. Open [**Releases → Latest**](https://github.com/pringleringlemandude-oss/Genshin-helper-Android/releases/latest).
2. Under **Assets**, tap **`GenshinHelper-Android-v1.0.1-arm64-v8a.apk`** (or the latest version) to download directly on your handheld, tablet, or phone.
3. Install via your device's Files app (or `adb install -r GenshinHelper-Android-*.apk`). *(Permanently signed starting in `v1.0.1` so all future releases update smoothly in-place without resetting logins or settings!)*

### Option 2 — Latest Dev Build (GitHub Actions)
Open the [**Actions → Android APK Build & Release**](https://github.com/pringleringlemandude-oss/Genshin-helper-Android/actions/workflows/android-build.yml) tab, click the latest green run on `android-odin2-v1`, and download **`GenshinHelper-Android-arm64-v8a-apk`** *(requires a GitHub account)*.

---

## Quick Start (First-Time Setup)

1. **Install & grant Overlay permission:** Open **Genshin Helper** and allow **"Display over other apps"** when prompted.
2. **Download map data on-device:** Tap **`Download Map Data`** (~15–20 MB from HoYoLAB's public map API; cached privately on your device).
3. **Optional — Enable controller hotkeys & HoYoLAB sync:**
   - Tap **`Enable Key Service`** → turn on **`Genshin Helper Gamepad Hotkeys`** in Android Accessibility Settings to use standard controller chords (Xbox / PS4 / PS5 / GameSir / Backbone) and optional rear paddles (`M1`/`M2`).
   - Tap **`Sign in (Main)`** *(100% optional)* if you want two-way pin sync with HoYoLAB Interactive Map / PC Genshin-Helper.
4. **Start Overlay FIRST, then launch Genshin:** Tap **`Start Overlay`**, accept Android's screen-capture prompt *(on Android 14–16, choose **"Entire screen"**)*, and then open Genshin Impact.
   - *Using a new device, tablet, or Touch mode?* Stand anywhere in the open world and tap **`🎯`** on the right-edge pill to **Auto-Calibrate** your top-left minimap in 1 tap (saved per screen resolution).
   - *Samsung One UI / 6–8 GB RAM tip:* Starting the overlay **before** launching Genshin prevents Samsung from closing Genshin in the background. If you do switch apps mid-game, open Samsung **Recents → tap Genshin Impact's app icon → "Keep open"** so Samsung won't force Genshin to reload!
   - *Android 14–16 / Samsung Accessibility tip:* If Android greys out the Key Service toggle for a sideloaded APK, open **Settings → Apps → Genshin Helper → 3-dot menu → Allow restricted settings** once.

---

## Features (`v1.0.1` — Multi-Device Handheld, Tablet & Touch Edition)

- **1-Tap Auto-Calibrate (`🎯`) & Multi-Device Scaling:** Automatically detects the top-left minimap (cyan player arrow + circular metallic rim ridge) on any screen size, aspect ratio (`16:9`, `16:10`, `20:9`), or Controller/Touch HUD, saving calibrations per screen resolution with tablet-scaled Small Map & Mini Guide defaults (plus **`Reset Layout`**).
- **Touchscreen Mode Ready:** Includes a 1-tap **Touch-Through Lock (`👆`/`🔒`)** on the right-edge micro-dock that makes **all 3 overlays** (Small Map, Mini Guide, and 360° Compass) 100% click-through during combat, plus a 1-tap **`↻` Sync** fallback when the full map is open.
- **Pure-Rust Computer Vision Tracking (`rust/gh-android-jni`):** Reuses upstream `gh-core`, `gh-cv`, and `gh-net` compiled directly to `arm64-v8a` (`libgenshin_cv.so`, 16 KB ELF page-aligned for Android 13–16) using **`rustls`** (zero OpenSSL, zero OpenCV C++ DLLs, zero Windows code).
- **Lightweight ~10 FPS Screen Capture (`MediaProjection`, API 33):** Captures only the calibrated top-left minimap square (`75, 20, 270×270` on `1920×1080`) and passes pixels zero-copy into Rust via `AndroidBitmap_lockPixels`.
- **Full-Screen Map (`M`) Auto-Sync:** When you open the in-game map (View/Map button), checks the full screen at ~1.5 FPS using an Android-scaled zoom slider & blue player arrow detector + upstream `locate_view_with_sift_fallback` (with submap head-to-head challenge for Chasm / Enkanomiya / Remuria / Ancient Sacred Mountain / Temple of Space / Nod-Krai), locking on in ~100–170 ms and flashing the edge pill green (`✓ SYNCED`).
- **On-Device HoYoLAB Map, Submap & Pin Data:** Downloads official public HoYoLAB map metadata, terrain rasters, HD color `.webp` tiles, pin locations (auto-syncing Teyvat plus any submap you enter), underground cave overlays, and pin guide notes/community screenshots straight to `/sdcard/Android/data/com.genshinhelper.odin/files/`.
- **Three Separate, Draggable Floating Overlays (`FLAG_NOT_FOCUSABLE`):**
  - **Small Map:** Hardware-accelerated native Android `Canvas` radar with HD terrain tiles, **Underground Cave Map Layer PNGs** + floor cycle (`⇅`), **Farming Route Polylines**, live player arrow + camera FOV cone, customizable searchable Pin Picker, zoom `-`/`+`, and tap-to-select pins.
  - **360° Directional Compass Bar:** Slim 1-line floating Mini-HUD showing a live camera-relative directional arrow, distance, elevation badge (`▲`/`▼`), route step, and **Target Lock** (`🔒`).
  - **Mini Guide:** Resizable (`⤡`), collapsible card showing target pin name, distance/bearing, **Multi-Tip Community Comments & Photos (`Tip 1/N`)**, `✓ Done`, and `Next ›`.
  - **Smart Auto-Hide & Safe Placement:** All windows stay clamped outside the top-left minimap box and automatically hide during **cutscenes, dialogue, menus, loading screens, full-screen map (`○ AUTO`), and Domains / Spiral Abyss / Teapot (`○ DOM`)**.
- **Farming Routes (`.ghroute.json` + 1-Click TSP Auto-Route):** Import PC Genshin-Helper `.ghroute.json` files or tap **`Auto-Route Nearby`** to generate an optimized Travelling Salesman (`gh-core::tsp_route`) path with proximity auto-advance and off-route **Detour** support.
- **Burst-Free Gamepad Hotkeys (`Y` Untouched!) — Odin 2 Paddles & Standard Controller Chords:**
  - **AYN Odin 2 Pro Back Paddles:** `M1` (`BUTTON_C`) = Mark Done, `M2` (`BUTTON_Z`) = Next Pin / Route Stop.
  - **Standard Controller Chords (works on Xbox / PlayStation / GameSir / Backbone controllers):**
    - `R3 + X` = Mark pin done · `R3 + B` = Undo last mark · `R3 + RB` = Next pin / stop
    - `R3 + LB` = Target Lock (aim camera & lock/cycle) · `R3 + A` = Next guide tip / photo
    - `L3 + A` *(or `R3 + D-Pad Up/Down`)* = Cycle Underground Cave Floor · `L3 + B` = Toggle Mini Guide
    - `L3 + X` = Clear Target Lock / Detour · `L3 + RB` = Toggle Small Map · `L3 + LB` = Hide/Show all overlays
- **Two-Way HoYoLAB Cloud Sync + 1-Tap Main / Alt Profile Switcher:** Switch between two completely isolated HoYoLAB accounts (`Main` / `Alt`) with separate saved cookies and local pin caches.
- **Privacy-First Opt-In Diagnostics:** Keeps only a tiny 350-event RAM-only ring buffer during normal play (zero disk writes) with an opt-in **`Save Debug Log`** checkbox (OFF by default), 1-tap scrubbed **`Export Log`**, and **`Clear Log`**.

---

## Privacy & Security

Everything in this fork is open-source and designed to be verifiable in a few minutes:

- **Zero Telemetry & Local-Only Processing:** All computer vision runs 100% offline on your device in Rust. Nothing is ever sent to any developer or third-party server. The only outbound network requests go to HoYoverse's official public map/HoYoLAB endpoints (`sg-public-api.hoyolab.com` / `act-upload.hoyoverse.com`).
- **HoYoLAB Login Is 100% Optional & Auditable:** You never have to sign in to use tracking, maps, routes, or local pin marks. If you opt in to HoYoLAB Cloud Sync:
  - [`HoYoLabLoginActivity.kt`](../android/app/src/main/java/com/genshinhelper/odin/ui/HoYoLabLoginActivity.kt) opens the official `https://www.hoyolab.com/home` site directly in Android's built-in WebView with **zero injected JavaScript**, and destroys the WebView immediately once verified.
  - [`HoYoLabCloudSync.kt`](../android/app/src/main/java/com/genshinhelper/odin/cloud/HoYoLabCloudSync.kt) stores session cookies strictly in Android's private app storage (`MODE_PRIVATE`, with `android:allowBackup="false"` in [`AndroidManifest.xml`](../android/app/src/main/AndroidManifest.xml) so Google Cloud Backup never uploads them) and sends them **only** to `sg-public-api.hoyolab.com/common/map_user/ys_obc/...`.
  - *Extra peace of mind:* HoYoLAB Interactive Map tracking works with a **separate, unlinked HoYoLAB account** — you don't need to sign in with the account linked to your main Genshin UID.
- **Opt-In, PII-Scrubbed Diagnostics ([`SessionLogger.kt`](../android/app/src/main/java/com/genshinhelper/odin/capture/SessionLogger.kt)):** By default, zero log files are written to disk during gameplay. When you tap **`Export Log`** (or enable opt-in **`Save Debug Log`** for troubleshooting), exported files contain only tracking diagnostics (map ID, coordinates, match confidence, auto-hide events, device model) and automatically redact any token/cookie/UID patterns.
- **Minimal Permissions & Key-Only Accessibility Service:** Only 5 permissions are declared in [`AndroidManifest.xml`](../android/app/src/main/AndroidManifest.xml) (`FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`, `INTERNET`). The optional hotkey service ([`OdinBackButtonService.kt`](../android/app/src/main/java/com/genshinhelper/odin/input/OdinBackButtonService.kt), [`odin_back_button_service.xml`](../android/app/src/main/res/xml/odin_back_button_service.xml)) explicitly sets `canRetrieveWindowContent="false"` and `canPerformGestures="false"` — it cannot read screen text or tap anything on your behalf.
- **Transparent Cloud Builds:** Every downloadable APK is compiled directly from this repository's source by [`.github/workflows/android-build.yml`](./workflows/android-build.yml).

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
