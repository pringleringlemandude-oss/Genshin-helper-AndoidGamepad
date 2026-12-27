//! Pure-Rust tracking stack wrapper for Android, mirroring upstream `gh-app::tracking_stack`
//! without any Windows, Linux X11/Wayland, or HUD dependencies.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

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

pub struct AndroidTrackingSession {
    #[allow(dead_code)]
    pub data_dir: PathBuf,
    #[allow(dead_code)]
    pub maps_db: Arc<MultimapDb>,
    pub hd_provider: Arc<HoyolabHdTileProvider>,
    pub global_relocator: Arc<TeyvatGlobalRelocator>,
    pub tracker: HybridMinimapTracker,
    pub map_guide: Arc<MapGuideStore>,
    pub last_debug_json: String,
}

impl Drop for AndroidTrackingSession {
    fn drop(&mut self) {
        self.map_guide.stop();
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
        global_relocator.warmup_async();
        global_relocator.warmup_region_classifier_async();

        let maps_db = locator.multimap_db_arc();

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
                disk_dir: ug_overlays_dir,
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
                terrain_data: locator.terrain_data().clone(),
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
            maps_db,
            hd_provider,
            global_relocator,
            tracker,
            map_guide,
            last_debug_json: "{}".to_owned(),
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
            floor_name: pose.floor_name,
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
