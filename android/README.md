# Genshin Helper — Minimal Android Fork (AYN Odin 2 Pro)

Lightweight, passive Android 13 fork of [`tuanminh26596/Genshin-helper`](https://github.com/tuanminh26596/Genshin-helper) built specifically for the **AYN Odin 2 Pro** (`1920x1080` landscape, Snapdragon 8 Gen 2, native controller mode).

## What's Included (v1)
- **Pure-Rust CV minimap tracking (`rust/gh-android-jni`):** Reuses upstream `gh-core`, `gh-cv`, and `gh-net` (`rustls` + `ring`, zero OpenSSL, zero Windows dependencies) compiled to `arm64-v8a` (`libgenshin_cv.so`).
- **Passive ~10 FPS capture (`MediaProjection` API 33):** Zero-copy `AndroidBitmap_lockPixels` JNI bridge reading only the calibrated Odin 2 Pro top-left minimap square (`75, 20, 270x270`).
- **On-device HoYoLAB map & pin download:** Fetches public map metadata, terrain rasters, HD color `.webp` tiles, pin locations, and official pin notes/screenshots straight to `/sdcard/Android/data/com.genshinhelper.odin/files/`.
- **Two separate, draggable & drag-to-resize (`⤡`) overlays:**
  - **Small Map** (native hardware-accelerated Canvas radar + live FOV cone + nearby pins)
  - **Mini Guide** (collapsible card with notes, screenshot, `✓ Done`, `Next ›`)
  - **Tight self-capture avoidance:** Clamped strictly outside the top-left minimap crop box (`(59, 4)` to `(361, 306)`).
- **AYN Odin 2 Pro back-button hotkeys:** Passive key-only `AccessibilityService` (`M1` / `BUTTON_C` = Mark Done, `M2` / `BUTTON_Z` = Next Pin) with zero interference on Genshin controller inputs.
- **Two-way HoYoLAB Cloud Sync:** Optional one-time HoYoLAB login pulls your PC marked pins on startup and pushes every `M1` / `✓ Done` press directly to HoYoLAB Cloud.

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
   - Open your fork on GitHub → **Actions** tab → click the latest **Android Odin 2 APK Build** run → download **`GenshinHelper-Odin2-arm64-v8a-apk`** (unzip to get `app-debug.apk`).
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
