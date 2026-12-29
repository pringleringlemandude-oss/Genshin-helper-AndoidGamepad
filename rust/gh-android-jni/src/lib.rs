//! JNI entrypoints for `com.genshinhelper.odin.cv.NativeCvBridge` (`libgenshin_cv.so`).

mod android_bitmap;
mod full_map_sync;
mod map_guide_bridge;
mod minimap_calibrate;
mod route_bridge;
mod tracker_bridge;

use gh_net::hd_assets::HoyolabHdTileProvider;
use jni::JNIEnv;
use jni::objects::{JClass, JObject, JString};
use jni::sys::{jboolean, jbyteArray, jdouble, jdoubleArray, jint, jstring};
use map_guide_bridge::{MapGuideStore, has_cached_pins, list_pin_labels_from_disk};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, OnceLock};
use tracker_bridge::{AndroidTrackingSession, has_valid_map_data, sync_map_data};

static SESSION: OnceLock<Mutex<Option<AndroidTrackingSession>>> = OnceLock::new();
static SYNC_PROGRESS: OnceLock<Mutex<String>> = OnceLock::new();

fn session_mutex() -> &'static Mutex<Option<AndroidTrackingSession>> {
    SESSION.get_or_init(|| Mutex::new(None))
}

fn sync_progress_mutex() -> &'static Mutex<String> {
    SYNC_PROGRESS.get_or_init(|| Mutex::new("Idle".to_owned()))
}

fn set_sync_progress(msg: &str) {
    if let Ok(mut guard) = sync_progress_mutex().lock() {
        guard.clear();
        guard.push_str(msg);
    }
    android_log::info(&format!("MapSync: {msg}"));
}

fn clone_hd_provider() -> Option<Arc<HoyolabHdTileProvider>> {
    session_mutex()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| Arc::clone(&s.hd_provider)))
}

fn clone_map_guide() -> Option<Arc<MapGuideStore>> {
    session_mutex()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| Arc::clone(&s.map_guide)))
}

#[cfg(target_os = "android")]
mod android_log {
    use std::ffi::{CString, c_char, c_int};

    const ANDROID_LOG_INFO: c_int = 4;
    const ANDROID_LOG_ERROR: c_int = 6;

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(prio: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    pub fn info(msg: &str) {
        write(ANDROID_LOG_INFO, msg);
    }

    pub fn error(msg: &str) {
        write(ANDROID_LOG_ERROR, msg);
    }

    fn write(prio: c_int, msg: &str) {
        if let (Ok(tag), Ok(text)) = (CString::new("GenshinCV"), CString::new(msg)) {
            unsafe {
                __android_log_write(prio, tag.as_ptr(), text.as_ptr());
            }
        }
    }
}

#[cfg(not(target_os = "android"))]
mod android_log {
    pub fn info(_msg: &str) {}
    pub fn error(_msg: &str) {}
}

fn empty_pose_array(env: &JNIEnv<'_>) -> jdoubleArray {
    let fallback = [f64::NAN, f64::NAN, f64::NAN, 0.0, -1.0];
    match env.new_double_array(5) {
        Ok(arr) => {
            let _ = env.set_double_array_region(&arr, 0, &fallback);
            arr.into_raw()
        }
        Err(_) => std::ptr::null_mut(),
    }
}

fn to_jstring(env: &JNIEnv<'_>, s: &str) -> jstring {
    match env.new_string(s) {
        Ok(js) => js.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeVersion(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let ver = format!(
        "genshin-cv-android {} (pure-rust + rustls)",
        gh_core::APP_VERSION
    );
    to_jstring(&env, &ver)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeHasMapData(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
) -> jboolean {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    u8::from(has_valid_map_data(&PathBuf::from(dir_str)))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeHasCachedPins(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
    map_id: jint,
) -> jboolean {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(_) => return 0,
    };
    u8::from(has_cached_pins(&PathBuf::from(dir_str), map_id))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeSyncProgress(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let msg = sync_progress_mutex()
        .lock()
        .map(|g| g.clone())
        .unwrap_or_else(|_| "Idle".to_owned());
    to_jstring(&env, &msg)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeSyncMapData(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
) -> jstring {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(e) => return to_jstring(&env, &format!("ERR: invalid dataDir string: {e}")),
    };

    let base_path = PathBuf::from(&dir_str);
    set_sync_progress("Starting HoYoLAB map download...");
    let outcome = match sync_map_data(&base_path, &|msg| set_sync_progress(msg)) {
        Ok(out_dir) => {
            set_sync_progress(&format!("Map data ready in {}", out_dir.display()));
            "OK".to_owned()
        }
        Err(err) => {
            set_sync_progress(&format!("Download failed: {err}"));
            android_log::error(&format!("nativeSyncMapData failed: {err}"));
            format!("ERR: {err}")
        }
    };

    to_jstring(&env, &outcome)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeInitTracker(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
    offline: jboolean,
) -> jboolean {
    let dir_str: String = match env.get_string(&data_dir) {
        Ok(s) => s.into(),
        Err(e) => {
            android_log::error(&format!("nativeInitTracker: invalid dataDir string: {e}"));
            return 0;
        }
    };

    let base_path = PathBuf::from(&dir_str);
    let is_offline = offline != 0;
    android_log::info(&format!(
        "nativeInitTracker: initializing from {} (offline={})",
        base_path.display(),
        is_offline
    ));

    match AndroidTrackingSession::init(&base_path, is_offline) {
        Ok(session) => {
            let cache_hit = session.global_relocator.loaded_from_cache();
            if let Ok(mut guard) = session_mutex().lock() {
                *guard = Some(session);
                android_log::info(&format!(
                    "nativeInitTracker: ready (relocator_cache_hit={cache_hit})"
                ));
                1
            } else {
                android_log::error("nativeInitTracker: session mutex poisoned");
                0
            }
        }
        Err(err) => {
            android_log::error(&format!("nativeInitTracker failed: {err}"));
            0
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeIsRelocatorReady(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    let ready = session_mutex()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| s.global_relocator.is_ready()))
        .unwrap_or(false);
    u8::from(ready)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeProcessMinimapBitmap(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    bitmap: JObject<'_>,
    timestamp_sec: jdouble,
) -> jdoubleArray {
    #[cfg(not(target_os = "android"))]
    {
        let _ = (&bitmap, timestamp_sec);
        return empty_pose_array(&env);
    }

    #[cfg(target_os = "android")]
    {
        let raw_env = env.get_raw() as *mut std::ffi::c_void;
        let raw_bmp = bitmap.as_raw() as *mut std::ffi::c_void;

        let locked = match unsafe { android_bitmap::LockedAndroidBitmap::lock(raw_env, raw_bmp) } {
            Ok(l) => l,
            Err(err) => {
                android_log::error(&format!("nativeProcessMinimapBitmap: {err}"));
                return empty_pose_array(&env);
            }
        };

        let pose_arr = {
            let mut guard = match session_mutex().lock() {
                Ok(g) => g,
                Err(_) => {
                    android_log::error("nativeProcessMinimapBitmap: session mutex poisoned");
                    return empty_pose_array(&env);
                }
            };
            let Some(session) = guard.as_mut() else {
                return empty_pose_array(&env);
            };

            match session.step_rgba(
                locked.info.width,
                locked.info.height,
                locked.info.stride as usize,
                locked.as_bytes(),
                timestamp_sec,
            ) {
                Ok(arr) => arr,
                Err(err) => {
                    android_log::error(&format!("nativeProcessMinimapBitmap step error: {err}"));
                    [f64::NAN, f64::NAN, f64::NAN, 0.0, -1.0]
                }
            }
        };

        drop(locked);

        match env.new_double_array(5) {
            Ok(arr) => {
                if env.set_double_array_region(&arr, 0, &pose_arr).is_ok() {
                    arr.into_raw()
                } else {
                    empty_pose_array(&env)
                }
            }
            Err(_) => std::ptr::null_mut(),
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeLastDebugJson(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let json = session_mutex()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| s.last_debug_json.clone()))
        .unwrap_or_else(|| "{}".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetMapMetaJson(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
) -> jstring {
    let json = clone_map_guide()
        .and_then(|mg| mg.map_meta(map_id))
        .and_then(|dto| serde_json::to_string(&dto).ok())
        .unwrap_or_else(|| "{}".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetColorTile(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
    zoom: jint,
    tx: jint,
    ty: jint,
) -> jbyteArray {
    let Some(hd) = clone_hd_provider() else {
        return std::ptr::null_mut();
    };
    let Some(bytes) = hd.get_color_tile_bytes(map_id, zoom, tx, ty, Some(true)) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeSyncMapPins(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
) -> jstring {
    let Some(mg) = clone_map_guide() else {
        return to_jstring(&env, "ERR: tracker not initialized");
    };
    match mg.sync_map_pins(map_id) {
        Ok(count) => {
            android_log::info(&format!("Synced {count} pins for map {map_id}"));
            to_jstring(&env, &format!("OK:{count}"))
        }
        Err(err) => {
            android_log::error(&format!("nativeSyncMapPins({map_id}) error: {err}"));
            to_jstring(&env, &format!("ERR: {err}"))
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetPinLabelsJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    data_dir: JString<'_>,
    map_id: jint,
) -> jstring {
    let labels = if let Some(mg) = clone_map_guide() {
        mg.list_pin_labels(map_id)
    } else if let Ok(dir) = env.get_string(&data_dir) {
        let dir_str: String = dir.into();
        list_pin_labels_from_disk(&PathBuf::from(dir_str), map_id)
    } else {
        Vec::new()
    };
    let json = serde_json::to_string(&labels).unwrap_or_else(|_| "[]".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeQueryNearbyPins(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
    world_x: jdouble,
    world_y: jdouble,
    radius_world: jdouble,
    category_filter: JString<'_>,
    limit: jint,
) -> jstring {
    let filter: String = env
        .get_string(&category_filter)
        .map(Into::into)
        .unwrap_or_default();
    let Some(mg) = clone_map_guide() else {
        return to_jstring(&env, "[]");
    };
    let pins = mg.query_nearby(
        map_id,
        world_x,
        world_y,
        radius_world.max(10.0),
        &filter,
        limit.clamp(1, 200) as usize,
    );
    let json = serde_json::to_string(&pins).unwrap_or_else(|_| "[]".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeFetchPinGuide(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pin_id: JString<'_>,
    map_id: jint,
) -> jstring {
    let pid: String = match env.get_string(&pin_id) {
        Ok(s) => s.into(),
        Err(_) => return to_jstring(&env, "{}"),
    };
    let Some(mg) = clone_map_guide() else {
        return to_jstring(&env, "{}");
    };
    let dto = mg.fetch_pin_guide(&pid, map_id);
    let json = serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetPinGuideImage(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pin_id: JString<'_>,
) -> jbyteArray {
    let pid: String = match env.get_string(&pin_id) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(mg) = clone_map_guide() else {
        return std::ptr::null_mut();
    };
    let Some(bytes) = mg.get_pin_guide_image(&pid) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeTryFullMapAnchor(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    bitmap: JObject<'_>,
    timestamp_sec: jdouble,
) -> jstring {
    #[cfg(not(target_os = "android"))]
    {
        let _ = (&bitmap, timestamp_sec);
        return to_jstring(&env, r#"{"map_open":false,"anchored":false}"#);
    }

    #[cfg(target_os = "android")]
    {
        let raw_env = env.get_raw() as *mut std::ffi::c_void;
        let raw_bmp = bitmap.as_raw() as *mut std::ffi::c_void;

        let locked = match unsafe { android_bitmap::LockedAndroidBitmap::lock(raw_env, raw_bmp) } {
            Ok(l) => l,
            Err(err) => {
                android_log::error(&format!("nativeTryFullMapAnchor: {err}"));
                return to_jstring(&env, r#"{"map_open":false,"anchored":false}"#);
            }
        };

        let json_out = {
            let mut guard = match session_mutex().lock() {
                Ok(g) => g,
                Err(_) => {
                    android_log::error("nativeTryFullMapAnchor: session mutex poisoned");
                    return to_jstring(&env, r#"{"map_open":false,"anchored":false}"#);
                }
            };
            let Some(session) = guard.as_mut() else {
                return to_jstring(&env, r#"{"map_open":false,"anchored":false}"#);
            };

            match session.try_full_map_anchor_rgba(
                locked.info.width,
                locked.info.height,
                locked.info.stride as usize,
                locked.as_bytes(),
                timestamp_sec,
            ) {
                Ok(snap) => {
                    if snap.anchored {
                        android_log::info(&format!(
                            "M_MAP_ANCHOR map={:?} x={:?} y={:?} ug={} floor={} slider={:.3}/{:.3}x{:.2}",
                            snap.map_id,
                            snap.world_x,
                            snap.world_y,
                            snap.is_underground,
                            snap.floor_name,
                            snap.slider_score,
                            snap.slider_ccoeff,
                            snap.slider_scale
                        ));
                    }
                    serde_json::to_string(&snap)
                        .unwrap_or_else(|_| r#"{"map_open":false,"anchored":false}"#.to_owned())
                }
                Err(err) => {
                    android_log::error(&format!("nativeTryFullMapAnchor error: {err}"));
                    r#"{"map_open":false,"anchored":false}"#.to_owned()
                }
            }
        };

        drop(locked);
        to_jstring(&env, &json_out)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeFetchPinTips(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    pin_id: JString<'_>,
    map_id: jint,
) -> jstring {
    let pid: String = match env.get_string(&pin_id) {
        Ok(s) => s.into(),
        Err(_) => return to_jstring(&env, "[]"),
    };
    let Some(mg) = clone_map_guide() else {
        return to_jstring(&env, "[]");
    };
    let tips = mg.fetch_pin_tips(&pid, map_id);
    let json = serde_json::to_string(&tips).unwrap_or_else(|_| "[]".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeFetchGuideImageByUrl(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    url: JString<'_>,
) -> jbyteArray {
    let url_str: String = match env.get_string(&url) {
        Ok(s) => s.into(),
        Err(_) => return std::ptr::null_mut(),
    };
    let Some(mg) = clone_map_guide() else {
        return std::ptr::null_mut();
    };
    let Some(bytes) = mg.fetch_guide_image_by_url(&url_str) else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetUndergroundOverlayMetaJson(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
    world_x: jdouble,
    world_y: jdouble,
    floor_id: jint,
) -> jstring {
    let json = session_mutex()
        .lock()
        .ok()
        .and_then(|g| {
            g.as_ref().map(|s| {
                let dto = s.get_underground_overlay_meta(map_id, world_x, world_y, floor_id);
                serde_json::to_string(&dto).unwrap_or_else(|_| "{}".to_owned())
            })
        })
        .unwrap_or_else(|| "{}".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGetUndergroundOverlayPng(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
    group_id: jint,
    floor_id: jint,
) -> jbyteArray {
    let bytes = session_mutex().lock().ok().and_then(|g| {
        g.as_ref()
            .and_then(|s| s.get_underground_overlay_png(map_id, group_id, floor_id))
    });
    let Some(bytes) = bytes else {
        return std::ptr::null_mut();
    };
    match env.byte_array_from_slice(&bytes) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeCycleUndergroundFloor(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let json = session_mutex()
        .lock()
        .ok()
        .and_then(|mut g| {
            g.as_mut().map(|s| {
                let res = s.cycle_underground_floor();
                serde_json::to_string(&res).unwrap_or_else(|_| "{}".to_owned())
            })
        })
        .unwrap_or_else(|| r#"{"ok":false,"message":"Tracker not running"}"#.to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeImportRouteJson(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    raw_json: JString<'_>,
) -> jstring {
    let raw: String = match env.get_string(&raw_json) {
        Ok(s) => s.into(),
        Err(_) => return to_jstring(&env, r#"{"ok":false,"error":"Invalid JSON string"}"#),
    };
    let dto = session_mutex()
        .lock()
        .ok()
        .and_then(|g| {
            g.as_ref()
                .map(|s| route_bridge::import_route_json(&s.routes_dir, &raw, &s.maps_db))
        })
        .unwrap_or_else(|| route_bridge::AndroidRouteDto::err("Start Overlay first so map DB is loaded"));
    let json = serde_json::to_string(&dto).unwrap_or_else(|_| r#"{"ok":false}"#.to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeGenerateAutoRoute(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    map_id: jint,
    filter_key: JString<'_>,
    start_x: jdouble,
    start_y: jdouble,
    max_stops: jint,
    exclude_ids_csv: JString<'_>,
) -> jstring {
    let filter: String = env.get_string(&filter_key).map(Into::into).unwrap_or_default();
    let exclude: String = env
        .get_string(&exclude_ids_csv)
        .map(Into::into)
        .unwrap_or_default();
    let dto = session_mutex()
        .lock()
        .ok()
        .and_then(|g| {
            g.as_ref().map(|s| {
                route_bridge::generate_auto_route(
                    &s.routes_dir,
                    &s.map_guide,
                    &s.maps_db,
                    map_id,
                    &filter,
                    start_x,
                    start_y,
                    max_stops.clamp(5, 80) as usize,
                    &exclude,
                )
            })
        })
        .unwrap_or_else(|| route_bridge::AndroidRouteDto::err("Start Overlay first so pins are loaded"));
    let json = serde_json::to_string(&dto).unwrap_or_else(|_| r#"{"ok":false}"#.to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeListSavedRoutes(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    let list = session_mutex()
        .lock()
        .ok()
        .and_then(|g| g.as_ref().map(|s| route_bridge::list_routes_dto(&s.routes_dir)))
        .unwrap_or_default();
    let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeLoadSavedRoute(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    filename: JString<'_>,
) -> jstring {
    let fname: String = match env.get_string(&filename) {
        Ok(s) => s.into(),
        Err(_) => return to_jstring(&env, r#"{"ok":false,"error":"Invalid filename"}"#),
    };
    let dto = session_mutex()
        .lock()
        .ok()
        .and_then(|g| {
            g.as_ref()
                .map(|s| route_bridge::load_route_dto(&s.routes_dir, &fname, &s.maps_db))
        })
        .unwrap_or_else(|| route_bridge::AndroidRouteDto::err("Start Overlay first"));
    let json = serde_json::to_string(&dto).unwrap_or_else(|_| r#"{"ok":false}"#.to_owned());
    to_jstring(&env, &json)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeAutoCalibrateMinimap(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    bitmap: JObject<'_>,
) -> jstring {
    #[cfg(not(target_os = "android"))]
    {
        let _ = &bitmap;
        return to_jstring(&env, r#"{"ok":false,"reason":"not_android"}"#);
    }

    #[cfg(target_os = "android")]
    {
        let raw_env = env.get_raw() as *mut std::ffi::c_void;
        let raw_bmp = bitmap.as_raw() as *mut std::ffi::c_void;

        let locked = match unsafe { android_bitmap::LockedAndroidBitmap::lock(raw_env, raw_bmp) } {
            Ok(l) => l,
            Err(err) => {
                android_log::error(&format!("nativeAutoCalibrateMinimap: {err}"));
                return to_jstring(&env, r#"{"ok":false,"reason":"bitmap_lock_failed"}"#);
            }
        };

        let frame = gh_core::frame::FrameView {
            data: locked.as_bytes(),
            width: locked.info.width,
            height: locked.info.height,
            stride: locked.info.stride as usize,
            format: gh_core::frame::PixelFormat::Rgba8,
        };
        let res = minimap_calibrate::auto_calibrate_minimap(frame);
        if res.ok {
            android_log::info(&format!(
                "AUTO_CAL OK {}x{} -> crop=({},{}) {}px center=({},{}) ridge={:.2} arrow_px={}",
                res.screen_w,
                res.screen_h,
                res.crop_x,
                res.crop_y,
                res.crop_size,
                res.center_x,
                res.center_y,
                res.ridge_score,
                res.arrow_pixels,
            ));
        } else {
            android_log::info(&format!(
                "AUTO_CAL FAIL {}x{}: {:?}",
                res.screen_w, res.screen_h, res.reason
            ));
        }
        drop(locked);
        let json_out = serde_json::to_string(&res)
            .unwrap_or_else(|_| r#"{"ok":false,"reason":"serialize_failed"}"#.to_owned());
        to_jstring(&env, &json_out)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_genshinhelper_odin_cv_NativeCvBridge_nativeDestroyTracker(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    if let Ok(mut guard) = session_mutex().lock() {
        *guard = None;
        android_log::info("nativeDestroyTracker: released");
    }
}
