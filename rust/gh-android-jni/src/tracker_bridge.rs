//! Pure-Rust tracking stack wrapper for Android, mirroring upstream `gh-app::tracking_stack`
//! without any Windows, Linux X11/Wayland, or HUD dependencies.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use crate::full_map_sync::{AndroidFullMapSync, FullMapSyncSnapshot};
use crate::map_guide_bridge::MapGuideStore;
use gh_core::assets::{REQUIRED_ASSETS, verify_data_dir};
use gh_core::config::HoyolabSyncConfig;
use gh_core::frame::{FrameView, PixelFormat};
use gh_core::multimap::MultimapDb;
use gh_core::traits::{TileProvider, UndergroundOverlaySource};
use gh_cv::global_relocator::TeyvatGlobalRelocator;
use gh_cv::locator::{LocatorPaths, MapLocator};
use gh_cv::minimap_tracker::{HybridMinimapTracker, MinimapPose, MinimapTrackerConfig, TrackerState};
use gh_cv::tile_cache::{LruTerrainTileCache, TileCacheConfig};
use gh_net::hd_assets::{
    HdTileConfig, HoyolabHdTileProvider, TILE_BASE, UndergroundOverlayConfig,
    UndergroundOverlayProvider,
};
use gh_net::hoyolab_sync::HoyolabSyncClient;
use serde::Serialize;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

const ANDROID_TILE_CACHE_CAPACITY: usize = 64;

#[derive(Debug, Clone, Serialize)]
pub struct PoseDebugSnapshot {
    pub state: String,
    pub map_id: Option<i32>,
    pub world_x: Option<f64>,
    pub world_y: Option<f64>,
    pub heading: Option<f64>,
    pub confidence: f64,
    pub is_underground: bool,
    pub floor_id: Option<i32>,
    pub floor_name: String,
    pub match_method: String,
    pub sift_inliers: usize,
    pub reason: Option<String>,
    pub relocator_ready: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct UndergroundOverlayMetaDto {
    pub has_overlay: bool,
    pub map_id: i32,
    pub group_id: i32,
    pub floor_id: i32,
    pub floor_short: String,
    pub floor_name: String,
    pub lx: f64,
    pub rx: f64,
    pub ly: f64,
    pub ry: f64,
    pub overlapping_count: usize,
    pub manual_locked: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct FloorCycleResultDto {
    pub ok: bool,
    pub mode: String,
    pub is_underground: bool,
    pub floor_id: Option<i32>,
    pub floor_name: String,
    pub total_floors: usize,
    pub message: String,
}

pub struct AndroidTrackingSession {
    #[allow(dead_code)]
    pub data_dir: PathBuf,
    pub ug_overlays_dir: PathBuf,
    pub routes_dir: PathBuf,
    #[allow(dead_code)]
    pub maps_db: Arc<MultimapDb>,
    pub hd_provider: Arc<HoyolabHdTileProvider>,
    pub ug_provider: Arc<UndergroundOverlayProvider>,
    pub global_relocator: Arc<TeyvatGlobalRelocator>,
    pub locator: Arc<MapLocator>,
    pub full_map_sync: AndroidFullMapSync,
    pub tracker: HybridMinimapTracker,
    pub map_guide: Arc<MapGuideStore>,
    pub last_debug_json: String,
    pub last_known_pos: Option<(i32, f64, f64)>,
    pub last_known_ts: f64,
    pub floor_cycle_cursor: Option<usize>,
}

impl Drop for AndroidTrackingSession {
    fn drop(&mut self) {
        self.map_guide.stop();
        self.ug_provider.close();
        self.hd_provider.close();
    }
}

/// Checks whether required tracking datasets (`multimap_v4.json`, `terrain_n2_v4.npz`,
/// `cave_masks_v4.npz`) are present and valid under `base_dir/data/` or `base_dir/`.
pub fn has_valid_map_data(base_dir: &Path) -> bool {
    let data_dir = resolve_android_data_dir(base_dir);
    verify_data_dir(&data_dir, &REQUIRED_ASSETS, false, "android").ready
}

/// Downloads & verifies official HoYoLAB public map datasets into `base_dir/data/`
/// using upstream `gh-net::hoyolab_sync` (`rustls`, zero OpenSSL).
pub fn sync_map_data(
    base_dir: &Path,
    progress_cb: &(dyn Fn(&str) + Send + Sync),
) -> Result<PathBuf, String> {
    let target_dir = base_dir.join("data");
    let client = HoyolabSyncClient::new();
    let cfg = HoyolabSyncConfig::default();
    client
        .sync_to_directory_with_cfg(&target_dir, &cfg, None, Some(progress_cb))
        .map_err(|e| e.to_string())
}

impl AndroidTrackingSession {
    /// Initializes the pure-Rust minimap tracker + Small Map tile/pin/guide store
    /// from `base_dir` (e.g. `/sdcard/Android/data/com.genshinhelper.odin/files/`).
    pub fn init(base_dir: &Path, offline: bool) -> Result<Self, String> {
        let data_dir = resolve_android_data_dir(base_dir);
        let status = verify_data_dir(&data_dir, &REQUIRED_ASSETS, false, "android");
        if !status.ready {
            return Err(format!(
                "map data missing or invalid in {} (missing={:?}, corrupt={:?})",
                data_dir.display(),
                status.missing,
                status.corrupted
            ));
        }

        let tiles_dir = base_dir.join("tiles");
        let ug_overlays_dir = base_dir.join("ug_overlays");
        let routes_dir = base_dir.join("routes");
        let cache_dir = base_dir.join("cache");
        let paimon_cache_path = cache_dir.join("paimon_tpl.png");
        let global_index_path = {
            let in_data = data_dir.join(gh_core::paths::GLOBAL_INDEX_FILENAME);
            if in_data.is_file() {
                in_data
            } else {
                cache_dir.join(gh_core::paths::GLOBAL_INDEX_FILENAME)
            }
        };

        std::fs::create_dir_all(&tiles_dir)
            .map_err(|e| format!("failed to create tiles dir {}: {e}", tiles_dir.display()))?;
        std::fs::create_dir_all(&ug_overlays_dir).map_err(|e| {
            format!(
                "failed to create ug_overlays dir {}: {e}",
                ug_overlays_dir.display()
            )
        })?;
        std::fs::create_dir_all(&cache_dir)
            .map_err(|e| format!("failed to create cache dir {}: {e}", cache_dir.display()))?;
        std::fs::create_dir_all(&routes_dir)
            .map_err(|e| format!("failed to create routes dir {}: {e}", routes_dir.display()))?;

        let mut locator = MapLocator::with_paths(
            LocatorPaths {
                db_path: Some(data_dir.join("multimap_v4.json")),
                terrain_npz_path: Some(data_dir.join("terrain_n2_v4.npz")),
                cave_masks_npz_path: Some(data_dir.join("cave_masks_v4.npz")),
                ui_anchors_npz_path: Some(data_dir.join("ui_anchors_v4.npz")),
                legacy_underground_db_path: Some(data_dir.join("underground_db.json")),
            },
            None,
        );

        let npz_path = Some(data_dir.join("terrain_n2_v4.npz"));
        let global_relocator = Arc::new(TeyvatGlobalRelocator::from_terrain_data_with_npz(
            locator.terrain_data(),
            npz_path.clone(),
            Some(global_index_path),
            true,
            false,
        ));
        locator.set_global_relocator(Some(Arc::clone(&global_relocator)));
        locator.set_view_sift_fallback(true);
        global_relocator.warmup_async();
        global_relocator.warmup_region_classifier_async();

        let maps_db = locator.multimap_db_arc();
        let terrain_data_clone = locator.terrain_data().clone();
        let locator = Arc::new(locator);

        let hd_provider = Arc::new(
            HoyolabHdTileProvider::from_config(HdTileConfig {
                disk_dir: tiles_dir.clone(),
                maps_db: Arc::clone(&maps_db),
                tile_base: TILE_BASE.to_owned(),
                timeout: if offline {
                    Duration::from_secs(1)
                } else {
                    Duration::from_secs(5)
                },
                async_fetch: true,
                offline,
                max_workers: if offline { 1 } else { 3 },
            })
            .map_err(|e| format!("HoyolabHdTileProvider init failed: {e}"))?,
        );

        let ug_provider = Arc::new(
            UndergroundOverlayProvider::from_config(UndergroundOverlayConfig {
                disk_dir: ug_overlays_dir.clone(),
                maps_db: Arc::clone(&maps_db),
                timeout: if offline {
                    Duration::from_secs(1)
                } else {
                    Duration::from_secs(8)
                },
                async_fetch: true,
                offline,
                max_workers: if offline { 1 } else { 2 },
            })
            .map_err(|e| format!("UndergroundOverlayProvider init failed: {e}"))?,
        );

        let tile_cache = Arc::new(
            LruTerrainTileCache::from_config(TileCacheConfig {
                max_tiles: ANDROID_TILE_CACHE_CAPACITY,
                npz_path,
                use_default_npz: false,
                disk_cache_dir: Some(tiles_dir),
                terrain_data: terrain_data_clone,
                tile_provider: Some(Arc::clone(&hd_provider) as Arc<dyn TileProvider>),
                async_fetch: true,
                ..Default::default()
            })
            .map_err(|e| format!("LruTerrainTileCache init failed: {e}"))?,
        );

        let tracker = HybridMinimapTracker::new(
            Arc::clone(&tile_cache),
            MinimapTrackerConfig::production_defaults(),
        )
        .map_err(|e| format!("HybridMinimapTracker init failed: {e}"))?
        .with_multimap_db(Arc::clone(&maps_db))
        .with_ug_provider(Arc::clone(&ug_provider) as Arc<dyn UndergroundOverlaySource>)
        .with_global_relocator(Arc::clone(&global_relocator))
        .with_paimon_cache_path(paimon_cache_path);

        let map_guide = Arc::new(MapGuideStore::new(cache_dir, Arc::clone(&maps_db), offline));
        let _ = map_guide.ensure_map_pins_loaded_local(2);

        Ok(Self {
            data_dir,
            ug_overlays_dir,
            routes_dir,
            maps_db,
            hd_provider,
            ug_provider,
            global_relocator,
            locator,
            full_map_sync: AndroidFullMapSync::new(),
            tracker,
            map_guide,
            last_debug_json: "{}".to_owned(),
            last_known_pos: None,
            last_known_ts: 0.0,
            floor_cycle_cursor: None,
        })
    }

    /// Processes a zero-copy RGBA8888 cropped minimap buffer and returns:
    /// `[x, y, heading, confidence, layer_id]`.
    pub fn step_rgba(
        &mut self,
        width: u32,
        height: u32,
        stride: usize,
        rgba_bytes: &[u8],
        timestamp_sec: f64,
    ) -> Result<[f64; 5], String> {
        let view = FrameView {
            width,
            height,
            stride,
            format: PixelFormat::Rgba8,
            data: rgba_bytes,
        };
        let now = if timestamp_sec.is_finite() && timestamp_sec > 0.0 {
            Some(timestamp_sec)
        } else {
            None
        };

        let pose = self
            .tracker
            .step(Some(view), now, None)
            .map_err(|e| format!("tracker.step failed: {e}"))?;

        if !matches!(
            pose.match_method.as_str(),
            "gate_rejected" | "gate_hold" | "paimon_pause" | "loading_pause" | "paused"
        ) && !matches!(
            pose.reason.as_deref(),
            Some("no_circular_minimap_border" | "blank_or_flash_frame" | "paimon_hidden" | "loading_screen")
        ) {
            self.full_map_sync.reset();
        }

        if let (Some(mid), Some(wx), Some(wy)) = (pose.map_id, pose.world_x, pose.world_y) {
            self.last_known_pos = Some((mid, wx, wy));
            if let Some(t) = now {
                self.last_known_ts = t;
            }
        }

        let result = pose_to_array(&pose);
        let debug = PoseDebugSnapshot {
            state: format!("{:?}", pose.state),
            map_id: pose.map_id,
            world_x: pose.world_x,
            world_y: pose.world_y,
            heading: best_heading(&pose),
            confidence: pose.confidence,
            is_underground: pose.is_underground,
            floor_id: pose.floor_id,
            floor_name: sanitize_en_floor_label(&pose.floor_name, pose.is_underground),
            match_method: pose.match_method,
            sift_inliers: pose.sift_inliers,
            reason: pose.reason,
            relocator_ready: self.global_relocator.is_ready(),
        };
        if let Ok(json) = serde_json::to_string(&debug) {
            self.last_debug_json = json;
        }
        Ok(result)
    }

    /// Processes a full-screen RGBA8888 capture (throttled ~1.5 Hz while minimap is hidden).
    /// Detects the Full-Screen Map (`M-Map`) across both PC and Android HUD scales, locates
    /// the player via upstream `MapLocator`, and anchors `HybridMinimapTracker::set_map_m_anchor`.
    pub fn try_full_map_anchor_rgba(
        &mut self,
        width: u32,
        height: u32,
        stride: usize,
        rgba_bytes: &[u8],
        timestamp_sec: f64,
    ) -> Result<FullMapSyncSnapshot, String> {
        let current_map_id = self.last_known_pos.map(|(mid, _, _)| mid);
        let snap = self.full_map_sync.step_rgba(
            width,
            height,
            stride,
            rgba_bytes,
            timestamp_sec,
            current_map_id,
            &self.locator,
            &mut self.tracker,
        )?;
        if snap.anchored {
            if let (Some(mid), Some(wx), Some(wy)) = (snap.map_id, snap.world_x, snap.world_y) {
                self.last_known_pos = Some((mid, wx, wy));
                if timestamp_sec.is_finite() && timestamp_sec > 0.0 {
                    self.last_known_ts = timestamp_sec;
                }
            }
            let debug = PoseDebugSnapshot {
                state: "Locked".to_owned(),
                map_id: snap.map_id,
                world_x: snap.world_x,
                world_y: snap.world_y,
                heading: snap.heading,
                confidence: 0.99,
                is_underground: snap.is_underground,
                floor_id: snap.floor_id,
                floor_name: snap.floor_name.clone(),
                match_method: "map_m_anchor".to_owned(),
                sift_inliers: 0,
                reason: None,
                relocator_ready: self.global_relocator.is_ready(),
            };
            if let Ok(json) = serde_json::to_string(&debug) {
                self.last_debug_json = json;
            }
        }
        Ok(snap)
    }

    /// Resolves metadata for the active underground cave overlay at `(map_id, wx, wy, floor_id)`
    /// and triggers non-blocking download into `ug_overlays_dir`.
    pub fn get_underground_overlay_meta(
        &self,
        map_id: i32,
        world_x: f64,
        world_y: f64,
        floor_id: i32,
    ) -> UndergroundOverlayMetaDto {
        let overlapping = self
            .ug_provider
            .find_overlapping_floors(map_id, world_x, world_y, 35.0);
        let manual_locked = self.tracker.manual_floor_locked();

        let matched = if floor_id > 0 {
            self.maps_db
                .get_floor_overlay(map_id, floor_id, None)
                .or_else(|| overlapping.iter().find(|r| r.floor_id == floor_id).cloned())
        } else {
            None
        };

        if let Some(rec) = matched {
            self.ug_provider
                .prefetch_overlay_async(map_id, Some(rec.group_id), rec.floor_id);
            UndergroundOverlayMetaDto {
                has_overlay: true,
                map_id,
                group_id: rec.group_id,
                floor_id: rec.floor_id,
                floor_short: sanitize_en_floor_label(&rec.floor_short, true),
                floor_name: sanitize_en_floor_label(&rec.floor_short, true),
                lx: rec.lx,
                rx: rec.rx,
                ly: rec.ly,
                ry: rec.ry,
                overlapping_count: overlapping.len(),
                manual_locked,
            }
        } else {
            UndergroundOverlayMetaDto {
                has_overlay: false,
                map_id,
                group_id: 0,
                floor_id: 0,
                floor_short: "G".to_owned(),
                floor_name: "Surface".to_owned(),
                lx: 0.0,
                rx: 0.0,
                ly: 0.0,
                ry: 0.0,
                overlapping_count: overlapping.len(),
                manual_locked,
            }
        }
    }

    /// Returns cached underground cave overlay PNG bytes (or triggers async download if absent).
    pub fn get_underground_overlay_png(
        &self,
        map_id: i32,
        group_id: i32,
        floor_id: i32,
    ) -> Option<Vec<u8>> {
        if floor_id <= 0 {
            return None;
        }
        let path = self
            .ug_overlays_dir
            .join(format!("{map_id}_g{group_id}_f{floor_id}.png"));
        if let Ok(bytes) = std::fs::read(&path)
            && !bytes.is_empty()
        {
            return Some(bytes);
        }
        self.ug_provider
            .prefetch_overlay_async(map_id, Some(group_id), floor_id);
        None
    }

    /// Mirrors PC `Alt + B`: cycles overlapping underground floors -> Surface (`G`) lock -> Auto unlock.
    pub fn cycle_underground_floor(&mut self) -> FloorCycleResultDto {
        let Some((map_id, wx, wy)) = self.last_known_pos else {
            return FloorCycleResultDto {
                ok: false,
                mode: "none".to_owned(),
                is_underground: false,
                floor_id: None,
                floor_name: "G".to_owned(),
                total_floors: 0,
                message: "Wait for position lock first".to_owned(),
            };
        };

        let mut floors = self.ug_provider.find_overlapping_floors(map_id, wx, wy, 40.0);
        floors.sort_by_key(|f| (f.floor_index, f.floor_id));
        let n = floors.len();

        if n == 0 {
            let _ = self.tracker.clear_manual_floor_lock();
            self.floor_cycle_cursor = None;
            return FloorCycleResultDto {
                ok: true,
                mode: "auto".to_owned(),
                is_underground: false,
                floor_id: None,
                floor_name: "G".to_owned(),
                total_floors: 0,
                message: "No underground caves here (Surface G)".to_owned(),
            };
        }

        // Cycle slots: 0..n-1 = underground floors, n = Surface (G) locked, n+1 = Auto unlock
        let next_slot = match self.floor_cycle_cursor {
            None => 0,
            Some(cur) => (cur + 1) % (n + 2),
        };
        let ts = if self.last_known_ts > 0.0 {
            Some(self.last_known_ts + 0.01)
        } else {
            None
        };

        if next_slot < n {
            let rec = &floors[next_slot];
            let label = if !rec.floor_short.is_empty() {
                rec.floor_short.clone()
            } else {
                format!("B{}", next_slot + 1)
            };
            self.ug_provider
                .prefetch_overlay_async(map_id, Some(rec.group_id), rec.floor_id);
            let _ = self.tracker.set_manual_anchor(
                map_id,
                wx,
                wy,
                true,
                Some(rec.floor_id),
                &label,
                true,
                ts,
            );
            self.floor_cycle_cursor = Some(next_slot);
            FloorCycleResultDto {
                ok: true,
                mode: "locked".to_owned(),
                is_underground: true,
                floor_id: Some(rec.floor_id),
                floor_name: label.clone(),
                total_floors: n,
                message: format!("Floor Lock: {label} ({}/{n})", next_slot + 1),
            }
        } else if next_slot == n {
            let _ = self
                .tracker
                .set_manual_anchor(map_id, wx, wy, false, None, "G", true, ts);
            self.floor_cycle_cursor = Some(next_slot);
            FloorCycleResultDto {
                ok: true,
                mode: "locked".to_owned(),
                is_underground: false,
                floor_id: None,
                floor_name: "G".to_owned(),
                total_floors: n,
                message: "Floor Lock: Surface (G)".to_owned(),
            }
        } else {
            let _ = self.tracker.clear_manual_floor_lock();
            self.floor_cycle_cursor = None;
            FloorCycleResultDto {
                ok: true,
                mode: "auto".to_owned(),
                is_underground: false,
                floor_id: None,
                floor_name: "G".to_owned(),
                total_floors: n,
                message: "Floor: Auto Detect".to_owned(),
            }
        }
    }
}

pub fn resolve_android_data_dir(base_dir: &Path) -> PathBuf {
    let nested = base_dir.join("data");
    if nested.join("multimap_v4.json").is_file() {
        return nested;
    }
    if base_dir.join("multimap_v4.json").is_file() {
        return base_dir.to_path_buf();
    }
    nested
}

fn best_heading(pose: &MinimapPose) -> Option<f64> {
    pose.camera_heading
        .or(pose.body_heading)
        .or(pose.view_heading)
}

fn sanitize_en_floor_label(raw: &str, is_underground: bool) -> String {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return if is_underground { "B1".to_owned() } else { "G".to_owned() };
    }
    if trimmed.is_ascii() {
        return trimmed.to_owned();
    }
    // Strip non-ASCII Vietnamese labels (e.g. "Mặt đất" / "Tầng hầm") down to clean English tags
    if is_underground {
        "B1".to_owned()
    } else {
        "G".to_owned()
    }
}

fn pose_to_array(pose: &MinimapPose) -> [f64; 5] {
    let x = pose.world_x.unwrap_or(f64::NAN);
    let y = pose.world_y.unwrap_or(f64::NAN);
    let heading = best_heading(pose).unwrap_or(f64::NAN);
    let confidence = pose.confidence;
    let layer_id = if pose.state == TrackerState::Lost || pose.world_x.is_none() {
        -1.0
    } else if pose.is_underground {
        pose.floor_id.map(f64::from).unwrap_or(1.0)
    } else {
        0.0
    };
    [x, y, heading, confidence, layer_id]
}
