# Genshin Helper — Android App (`android/`)

Lightweight, strictly passive **Android 13–16 (`minSdk 33`, `targetSdk 33`, `arm64-v8a`, 16 KB page-aligned)** fork of [`tuanminh26596/Genshin-helper`](https://github.com/tuanminh26596/Genshin-helper) for **AYN Odin 2 Pro**, **Android tablets** (e.g. Samsung Galaxy Tab S9 FE `16:10`), and **phones** (Controller & Touch modes).

## What's Included (`v1.0.0`)

- **1-Tap Auto-Calibrate (`🎯`) & Per-Resolution Scaling:** Pure-Rust cyan-arrow + circular-rim minimap detector works across arbitrary aspect ratios (`16:9`, `16:10`, `20:9`) and Controller/Touch layouts, saving calibrations per screen resolution with tablet-scaled defaults + `Reset Layout`.
- **Touchscreen Mode Helpers:** 1-tap **Touch-Through Lock (`👆`/`🔒`)** on the floating edge dock makes **all 3 overlays** (Small Map, Mini Guide, and 360° Compass) pass combat touches straight through to Genshin, plus 1-tap **`↻` Full-Map Sync** fallback when the in-game map is open.

- **Pure-Rust CV Minimap & Full-Map Tracking (`rust/gh-android-jni`):** Reuses upstream `gh-core`, `gh-cv`, and `gh-net` (`rustls` + `ring`, zero OpenSSL, zero Windows dependencies) compiled to `arm64-v8a` (`libgenshin_cv.so`).
- **Passive ~10 FPS Screen Capture (`MediaProjection`, API 33):** Zero-copy `AndroidBitmap_lockPixels` JNI bridge reading only the calibrated top-left minimap crop (`75, 20, 270×270`), plus ~1.5 Hz **Full-Screen Map (`M`) Auto-Sync** when you open the in-game map (with Chasm / Enkanomiya / Remuria / Ancient Sacred Mountain / Temple of Space / Nod-Krai submap head-to-head detection).
- **On-Device HoYoLAB Map, Submap & Pin Data:** Fetches public map metadata, terrain rasters, HD color `.webp` tiles, pin locations (auto-syncing any submap you enter), underground cave map layers, and multi-tip community comments/screenshots straight to `/sdcard/Android/data/com.genshinhelper.odin/files/`.
- **Three Separate, Draggable Overlays (`FLAG_NOT_FOCUSABLE`):**
  - **Small Map:** Native hardware-accelerated `Canvas` radar with HD terrain tiles, underground cave overlays + floor cycle (`⇅`), farming route polylines, live FOV cone, and searchable Pin Picker.
  - **360° Directional Compass Bar:** Slim floating Mini-HUD with live camera-relative directional arrow, distance, elevation (`▲`/`▼`), route stop, and **Target Lock (`🔒`)**.
  - **Mini Guide:** Drag-to-resize (`⤡`), collapsible card with **Multi-Tip Community Comments & Photos (`Tip 1/N`)**, `✓ Done`, and `Next ›`.
  - **Smart Auto-Hide & Safe Placement:** Clamped strictly outside the top-left minimap box and automatically hides during cutscenes, dialogue, menus, full-screen map (`○ AUTO`), and Domains / Spiral Abyss / Teapot (`○ DOM`).
- **Farming Routes:** 1-click **Auto-Route Nearby** (upstream TSP solver) + PC **`.ghroute.json`** import with proximity auto-advance and off-route detour support.
- **Burst-Free Gamepad Hotkeys (`Y` Untouched!):** Passive key-only `AccessibilityService` (`canRetrieveWindowContent="false"`, `canPerformGestures="false"`):
  - **Odin 2 Pro Back Paddles:** `M1` (`BUTTON_C`) = Mark Done · `M2` (`BUTTON_Z`) = Next Pin / Route Stop.
  - **Standard Controller Chords:** `R3+X` Mark · `R3+B` Undo · `R3+RB` Next · `R3+LB` Target Lock · `R3+A` Next Tip · `L3+A` *(or `R3+D-Pad Up/Down`)* Cycle Floor · `L3+B` Toggle Guide · `L3+X` Clear Lock/Detour · `L3+RB` Toggle Map · `L3+LB` Hide/Show All.
- **Two-Way HoYoLAB Cloud Sync + Main/Alt Profile Switcher:** Optional login with isolated cookies and local pin caches per profile (`Main` / `Alt`).
- **Privacy-First Opt-In Diagnostics:** RAM-only 350-event ring buffer by default (zero disk writes), with opt-in **`Save Debug Log`**, scrubbed **`Export Log`**, and **`Clear Log`**.

> **Account safety note:** Even though this fork is purely passive (screen-reading only), third-party overlays technically sit outside HoYoverse's Terms of Service. Always test new builds on an alternate account first.

---

## Pulling Future PC Map & Tracking Updates Safely

Because all Android code is isolated in `rust/gh-android-jni/`, `android/`, and `.github/workflows/android-build.yml` (zero edits to upstream PC crates), pulling future PC updates is safe and painless:

1. **Fetch upstream changes from `tuanminh26596/Genshin-helper`:**
   ```powershell
   git fetch upstream
   ```
2. **Test the merge on a fresh sync branch (never overwrite your working branch directly!):**
   ```powershell
   git checkout android-odin2-v1
   git checkout -b android-odin2-sync-test
   git merge upstream/main
   ```
3. **Push the test branch to your fork so GitHub Actions builds a fresh APK in the cloud:**
   ```powershell
   git push -u origin android-odin2-sync-test
   ```
4. **Download & test the new APK:**
   - Open your fork on GitHub → **Actions** tab → click the latest **Android APK Build & Release** run → download **`GenshinHelper-Android-arm64-v8a-apk`** (unzip to get `app-debug.apk`).
   - Install onto your Odin 2 Pro and test in-game!
5. **If it works great, merge it into `android-odin2-v1`:**
   ```powershell
   git checkout android-odin2-v1
   git merge android-odin2-sync-test
   git push origin android-odin2-v1
   ```
   *(If an upstream update breaks compilation, your working `android-odin2-v1` branch is still untouched!)*

---

## Local Build Commands (Optional, on Windows PC)

```powershell
# 1. Build arm64-v8a Rust CV library
$env:ANDROID_NDK_HOME = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.2.12479018"
cd rust\gh-android-jni
cargo ndk -t arm64-v8a -P 33 -o ..\..\android\app\src\main\jniLibs build --release

# 2. Build Android 13 APK
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
cd ..\..\android
.\gradlew.bat assembleDebug --no-daemon

# 3. Install via ADB
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```
