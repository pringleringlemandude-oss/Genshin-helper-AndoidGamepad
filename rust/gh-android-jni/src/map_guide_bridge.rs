//! Small Map pin catalog & Mini Guide bridge backed by upstream `gh-core` and `gh-net`.
//!
//! Uses `rustls` (zero OpenSSL) and caches parsed pins per map in `<base_dir>/cache/`
//! so startup is fast and offline-friendly after the first sync.

use gh_core::multimap::MultimapDb;
use gh_net::pin_guide::{
    HoYoLABLabelCatalog, PinGuideFetcher, clean_guide_text, is_allowed_provider_image_url,
    resized_image_url,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const HOYOLAB_STATIC_API: &str = "https://sg-public-api-static.hoyolab.com/common/map_user/ys_obc";
const HOYOLAB_PUBLIC_API: &str = "https://sg-public-api.hoyolab.com/common/map_user/ys_obc";
const USER_AGENT_STR: &str = "Mozilla/5.0 (Linux; Android 13; Odin2) GenshinHelper";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MapPinEntry {
    pub id: String,
    pub label_id: i32,
    pub name: String,
    pub category: String,
    pub x: f64,
    pub y: f64,
    pub floor_id: Option<i32>,
    pub is_waypoint: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct PinLabelSummaryDto {
    pub label_id: i32,
    pub name: String,
    pub category: String,
    pub count: usize,
}

#[derive(Debug, Clone, Serialize)]
pub struct NearbyPinDto {
    pub id: String,
    pub label_id: i32,
    pub name: String,
    pub category: String,
    pub x: f64,
    pub y: f64,
    pub dist: f64,
    pub floor_id: Option<i32>,
    pub is_waypoint: bool,
}

#[derive(Debug, Clone, Serialize)]
pub struct MapMetaDto {
    pub map_id: i32,
    pub name: String,
    pub map_version: String,
    pub origin_x: f64,
    pub origin_y: f64,
    pub total_w: f64,
    pub total_h: f64,
    pub min_zoom: i32,
    pub max_zoom: i32,
}

#[derive(Debug, Clone, Serialize)]
pub struct PinGuideDto {
    pub ok: bool,
    pub pin_id: String,
    pub description: String,
    pub image_url: String,
    pub has_image: bool,
    pub lang: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct GuideTipDto {
    pub index: usize,
    pub total: usize,
    pub author: String,
    pub text: String,
    pub image_url: String,
}

pub struct MapGuideStore {
    cache_dir: PathBuf,
    maps_db: Arc<MultimapDb>,
    label_catalog: Arc<HoYoLABLabelCatalog>,
    guide_fetcher: PinGuideFetcher,
    pins_by_map: Mutex<HashMap<i32, Vec<MapPinEntry>>>,
    guide_images: Mutex<HashMap<String, Arc<[u8]>>>,
}

impl MapGuideStore {
    pub fn new(cache_dir: PathBuf, maps_db: Arc<MultimapDb>, offline: bool) -> Self {
        let label_catalog = Arc::new(if offline {
            HoYoLABLabelCatalog::new_offline()
        } else {
            HoYoLABLabelCatalog::new()
        });
        let lang_getter: Arc<dyn Fn() -> String + Send + Sync> = Arc::new(|| "en".to_owned());
        let guide_fetcher = if offline {
            PinGuideFetcher::new_offline(lang_getter)
        } else {
            PinGuideFetcher::new(lang_getter)
        };
        Self {
            cache_dir,
            maps_db,
            label_catalog,
            guide_fetcher,
            pins_by_map: Mutex::new(HashMap::new()),
            guide_images: Mutex::new(HashMap::new()),
        }
    }

    pub fn map_meta(&self, map_id: i32) -> Option<MapMetaDto> {
        let m = self.maps_db.map(map_id)?;
        let d2 = m.detail_v2.as_ref()?;
        Some(MapMetaDto {
            map_id,
            name: HoYoLABLabelCatalog::get_map_name(map_id, Some("en"), &m.name),
            map_version: d2.map_version.clone(),
            origin_x: d2.origin[0],
            origin_y: d2.origin[1],
            total_w: d2.total_size[0],
            total_h: d2.total_size[1],
            min_zoom: d2.min_zoom,
            max_zoom: d2.max_zoom,
        })
    }

    /// Loads cached pins from disk (or falls back to built-in waypoints) without network I/O.
    pub fn ensure_map_pins_loaded_local(&self, map_id: i32) -> usize {
        if let Ok(guard) = self.pins_by_map.lock()
            && let Some(existing) = guard.get(&map_id)
            && !existing.is_empty()
        {
            return existing.len();
        }

        let cache_file = self.pin_cache_path(map_id);
        let loaded = if cache_file.is_file() {
            std::fs::read_to_string(&cache_file)
                .ok()
                .and_then(|s| serde_json::from_str::<Vec<MapPinEntry>>(&s).ok())
                .unwrap_or_default()
        } else {
            Vec::new()
        };

        let pins = if !loaded.is_empty() {
            loaded
        } else {
            self.waypoints_only(map_id)
        };
        let count = pins.len();
        if let Ok(mut guard) = self.pins_by_map.lock() {
            guard.insert(map_id, pins);
        }
        count
    }

    /// Downloads HoYoLAB's public point list + English label names for `map_id`, caches
    /// them to `<base_dir>/cache/pins_map_<id>.json`, and updates the in-memory store.
    pub fn sync_map_pins(&self, map_id: i32) -> Result<usize, String> {
        let labels = self
            .label_catalog
            .fetch_sync(map_id, Some("en"))
            .unwrap_or_default();

        let client = reqwest::blocking::Client::builder()
            .user_agent(USER_AGENT_STR)
            .timeout(Duration::from_secs(30))
            .build()
            .map_err(|e| format!("HTTP client error: {e}"))?;

        let mut payload: Option<Value> = None;
        for base in [HOYOLAB_STATIC_API, HOYOLAB_PUBLIC_API] {
            let url = format!("{base}/v2/map/point/list?map_id={map_id}&app_sn=ys_obc&lang=en-us");
            if let Ok(resp) = client
                .get(&url)
                .header("Origin", "https://act.hoyolab.com")
                .header("Referer", "https://act.hoyolab.com/")
                .send()
                && resp.status().is_success()
                && let Ok(v) = resp.json::<Value>()
            {
                if v.pointer("/data/point_list").and_then(Value::as_array).is_some() {
                    payload = Some(v);
                    break;
                }
            }
        }

        let Some(root) = payload else {
            let fallback_count = self.ensure_map_pins_loaded_local(map_id);
            return Err(format!(
                "Could not fetch HoYoLAB pins for map {map_id} (keeping {fallback_count} local waypoints)"
            ));
        };

        let mut label_names: HashMap<i32, String> = labels.into_iter().collect();
        if let Some(arr) = root.pointer("/data/label_list").and_then(Value::as_array) {
            for item in arr {
                let id = item.get("id").and_then(Value::as_i64).unwrap_or(0) as i32;
                let name = item.get("name").and_then(Value::as_str).unwrap_or("").trim();
                if id > 0 && !name.is_empty() {
                    label_names.entry(id).or_insert_with(|| name.to_owned());
                }
            }
        }

        let mut pins = Vec::new();
        if let Some(points) = root.pointer("/data/point_list").and_then(Value::as_array) {
            pins.reserve(points.len());
            for pt in points {
                let Some(id_num) = pt.get("id").and_then(Value::as_i64) else {
                    continue;
                };
                let Some(x) = pt.get("x_pos").and_then(value_as_f64) else {
                    continue;
                };
                let Some(y) = pt.get("y_pos").and_then(value_as_f64) else {
                    continue;
                };
                let label_id = pt.get("label_id").and_then(Value::as_i64).unwrap_or(0) as i32;
                let name = label_names
                    .get(&label_id)
                    .cloned()
                    .unwrap_or_else(|| format!("Pin #{label_id}"));
                let category = classify_category(&name, label_id);
                let is_waypoint = category == "waypoint";
                let floor_id = pt
                    .pointer("/point_group/floor_id")
                    .or_else(|| pt.pointer("/ext_attrs_map/floor_id"))
                    .or_else(|| pt.get("floor_id"))
                    .and_then(Value::as_i64)
                    .map(|v| v as i32);

                pins.push(MapPinEntry {
                    id: id_num.to_string(),
                    label_id,
                    name,
                    category,
                    x,
                    y,
                    floor_id,
                    is_waypoint,
                });
            }
        }

        if pins.is_empty() {
            pins = self.waypoints_only(map_id);
        }

        let count = pins.len();
        if let Ok(json) = serde_json::to_string(&pins) {
            let _ = std::fs::create_dir_all(&self.cache_dir);
            let _ = std::fs::write(self.pin_cache_path(map_id), json);
        }
        if let Ok(mut guard) = self.pins_by_map.lock() {
            guard.insert(map_id, pins);
        }
        Ok(count)
    }

    pub fn list_pin_labels(&self, map_id: i32) -> Vec<PinLabelSummaryDto> {
        let _ = self.ensure_map_pins_loaded_local(map_id);
        let Ok(guard) = self.pins_by_map.lock() else {
            return Vec::new();
        };
        let Some(pins) = guard.get(&map_id) else {
            return Vec::new();
        };

        let mut by_label: HashMap<i32, (String, String, usize)> = HashMap::new();
        for p in pins {
            let entry = by_label
                .entry(p.label_id)
                .or_insert_with(|| (p.name.clone(), p.category.clone(), 0));
            entry.2 += 1;
        }

        let mut out: Vec<PinLabelSummaryDto> = by_label
            .into_iter()
            .map(|(label_id, (name, category, count))| PinLabelSummaryDto {
                label_id,
                name,
                category,
                count,
            })
            .collect();

        out.sort_by(|a, b| {
            category_sort_rank(&a.category)
                .cmp(&category_sort_rank(&b.category))
                .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
        });
        out
    }

    pub fn query_nearby(
        &self,
        map_id: i32,
        world_x: f64,
        world_y: f64,
        radius_world: f64,
        category_filter: &str,
        limit: usize,
    ) -> Vec<NearbyPinDto> {
        let _ = self.ensure_map_pins_loaded_local(map_id);
        let filter = category_filter.trim().to_ascii_lowercase();
        let id_set: Option<std::collections::HashSet<i32>> = filter
            .strip_prefix("ids:")
            .map(|csv| {
                csv.split(',')
                    .filter_map(|tok| tok.trim().parse::<i32>().ok())
                    .collect()
            });
        let max_dist_sq = radius_world * radius_world;

        let Ok(guard) = self.pins_by_map.lock() else {
            return Vec::new();
        };
        let Some(pins) = guard.get(&map_id) else {
            return Vec::new();
        };

        let mut nearby: Vec<NearbyPinDto> = pins
            .iter()
            .filter(|p| {
                if let Some(ref ids) = id_set {
                    return ids.contains(&p.label_id);
                }
                match filter.as_str() {
                    "" | "all" => true,
                    "oculus" => p.category == "oculus",
                    "chests" => p.category == "chest",
                    "puzzles" => p.category == "puzzle",
                    "waypoints" | "tp" => p.is_waypoint || p.category == "waypoint",
                    other => p.category == other || p.name.to_ascii_lowercase().contains(other),
                }
            })
            .filter_map(|p| {
                let dx = p.x - world_x;
                let dy = p.y - world_y;
                let d2 = dx * dx + dy * dy;
                if d2 <= max_dist_sq {
                    Some(NearbyPinDto {
                        id: p.id.clone(),
                        label_id: p.label_id,
                        name: p.name.clone(),
                        category: p.category.clone(),
                        x: p.x,
                        y: p.y,
                        dist: d2.sqrt(),
                        floor_id: p.floor_id,
                        is_waypoint: p.is_waypoint,
                    })
                } else {
                    None
                }
            })
            .collect();

        nearby.sort_by(|a, b| a.dist.total_cmp(&b.dist));
        if nearby.len() > limit {
            nearby.truncate(limit);
        }
        nearby
    }

    /// Fetches official HoYoLAB pin description + reference screenshot via upstream `PinGuideFetcher`.
    pub fn fetch_pin_guide(&self, pin_id: &str, map_id: i32) -> PinGuideDto {
        let guide = self.guide_fetcher.fetch_sync(pin_id, map_id, Some("en"));
        let has_image = if let Some(ref bytes) = guide.image_bytes {
            if let Ok(mut img_guard) = self.guide_images.lock() {
                if img_guard.len() > 24 {
                    img_guard.clear();
                }
                img_guard.insert(pin_id.to_owned(), Arc::clone(bytes));
            }
            true
        } else {
            false
        };

        PinGuideDto {
            ok: guide.ok,
            pin_id: guide.pin_id,
            description: guide.description,
            image_url: guide.image_url,
            has_image,
            lang: guide.lang,
        }
    }

    pub fn get_pin_guide_image(&self, pin_id: &str) -> Option<Vec<u8>> {
        self.guide_images
            .lock()
            .ok()
            .and_then(|g| g.get(pin_id).map(|b| b.to_vec()))
    }

    /// Fetches Tip #1 (official HoYoLAB description + image) PLUS community comment tips &
    /// screenshots from HoYoLAB's public point comment API so users can cycle `‹ 1/N ›` tips!
    pub fn fetch_pin_tips(&self, pin_id: &str, map_id: i32) -> Vec<GuideTipDto> {
        let mut raw_tips: Vec<(String, String, String)> = Vec::new();
        let official = self.fetch_pin_guide(pin_id, map_id);
        let official_desc = official.description.trim().to_owned();
        let official_img = official.image_url.trim().to_owned();
        if !official_desc.is_empty() || !official_img.is_empty() {
            raw_tips.push(("HoYoLAB".to_owned(), official_desc, official_img));
        }

        if !self.guide_fetcher.is_offline() && pin_id.bytes().all(|b| b.is_ascii_digit()) && !pin_id.is_empty() {
            if let Ok(client) = reqwest::blocking::Client::builder()
                .user_agent(USER_AGENT_STR)
                .timeout(Duration::from_secs(6))
                .build()
            {
                let url = format!(
                    "{HOYOLAB_PUBLIC_API}/v2/map/point/comment/list?point_id={pin_id}&map_id={map_id}&app_sn=ys_obc&lang=en-us&page_size=8&page_num=1"
                );
                if let Ok(resp) = client
                    .get(&url)
                    .header("Origin", "https://act.hoyolab.com")
                    .header("Referer", "https://act.hoyolab.com/")
                    .send()
                    && resp.status().is_success()
                    && let Ok(v) = resp.json::<Value>()
                    && let Some(list) = v.pointer("/data/list").and_then(Value::as_array)
                {
                    let mut seen_img: std::collections::HashSet<String> = raw_tips
                        .iter()
                        .filter(|(_, _, img)| !img.is_empty())
                        .map(|(_, _, img)| img.clone())
                        .collect();
                    for item in list {
                        let author = item
                            .pointer("/user/nickname")
                            .or_else(|| item.get("nickname"))
                            .and_then(Value::as_str)
                            .unwrap_or("Traveler")
                            .trim()
                            .to_owned();
                        let raw_content = item
                            .get("content")
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let text = clean_guide_text(raw_content);
                        let mut imgs: Vec<String> = Vec::new();
                        if let Some(arr) = item.get("img_list").and_then(Value::as_array) {
                            for im in arr {
                                if let Some(u) = im.as_str().or_else(|| im.get("url").and_then(Value::as_str)) {
                                    let trimmed = u.trim();
                                    if is_allowed_provider_image_url(trimmed) {
                                        imgs.push(trimmed.to_owned());
                                    }
                                }
                            }
                        }
                        if imgs.is_empty() {
                            for u in extract_img_srcs(raw_content) {
                                if is_allowed_provider_image_url(&u) {
                                    imgs.push(u);
                                }
                            }
                        }
                        let best_img = imgs
                            .into_iter()
                            .find(|u| seen_img.insert(u.clone()))
                            .unwrap_or_default();
                        if text.is_empty() && best_img.is_empty() {
                            continue;
                        }
                        // Skip super-short unhelpful comments when they have no screenshot
                        if best_img.is_empty() && text.len() < 12 {
                            continue;
                        }
                        raw_tips.push((author, text, best_img));
                        if raw_tips.len() >= 8 {
                            break;
                        }
                    }
                }
            }
        }

        let total = raw_tips.len();
        raw_tips
            .into_iter()
            .enumerate()
            .map(|(i, (author, text, image_url))| GuideTipDto {
                index: i + 1,
                total,
                author,
                text,
                image_url,
            })
            .collect()
    }

    /// Downloads & caches a guide screenshot image by URL using `rustls`.
    pub fn fetch_guide_image_by_url(&self, raw_url: &str) -> Option<Vec<u8>> {
        let trimmed = raw_url.trim();
        if trimmed.is_empty() || !is_allowed_provider_image_url(trimmed) {
            return None;
        }
        let key = format!("url:{trimmed}");
        if let Ok(g) = self.guide_images.lock()
            && let Some(hit) = g.get(&key)
        {
            return Some(hit.to_vec());
        }
        if self.guide_fetcher.is_offline() {
            return None;
        }
        let target = resized_image_url(trimmed);
        let client = reqwest::blocking::Client::builder()
            .user_agent(USER_AGENT_STR)
            .timeout(Duration::from_secs(8))
            .build()
            .ok()?;
        let resp = client
            .get(&target)
            .header("Referer", "https://act.hoyolab.com/")
            .send()
            .ok()?;
        if !resp.status().is_success() {
            return None;
        }
        let bytes = resp.bytes().ok()?;
        if bytes.is_empty() || bytes.len() > 8 * 1024 * 1024 {
            return None;
        }
        let vec = bytes.to_vec();
        if let Ok(mut g) = self.guide_images.lock() {
            if g.len() > 32 {
                g.clear();
            }
            g.insert(key, Arc::from(vec.as_slice()));
        }
        Some(vec)
    }

    pub fn stop(&self) {
        self.guide_fetcher.stop();
    }

    fn pin_cache_path(&self, map_id: i32) -> PathBuf {
        self.cache_dir.join(format!("pins_map_{map_id}.json"))
    }

    fn waypoints_only(&self, map_id: i32) -> Vec<MapPinEntry> {
        let Some(meta) = self.maps_db.map(map_id) else {
            return Vec::new();
        };
        meta.waypoints
            .iter()
            .map(|wp| MapPinEntry {
                id: wp.id.to_string(),
                label_id: wp.label_id,
                name: if wp.is_primary {
                    "Statue / Domain".to_owned()
                } else {
                    "Teleport Waypoint".to_owned()
                },
                category: "waypoint".to_owned(),
                x: wp.x_pos,
                y: wp.y_pos,
                floor_id: wp.point_group.as_ref().and_then(|pg| pg.floor_id),
                is_waypoint: true,
            })
            .collect()
    }
}

fn value_as_f64(v: &Value) -> Option<f64> {
    v.as_f64()
        .or_else(|| v.as_i64().map(|n| n as f64))
        .or_else(|| v.as_str().and_then(|s| s.trim().parse::<f64>().ok()))
}

fn classify_category(name: &str, label_id: i32) -> String {
    let lower = name.to_ascii_lowercase();
    if lower.contains("oculus")
        || lower.contains("crimson agate")
        || lower.contains("lumenspar")
        || lower.contains("plume of purifying")
        || lower.contains("spirit carp")
        || lower.contains("bell of")
    {
        return "oculus".to_owned();
    }
    if lower.contains("chest") || lower.contains("shrine of depths") {
        return "chest".to_owned();
    }
    if lower.contains("seelie")
        || lower.contains("challenge")
        || lower.contains("puzzle")
        || lower.contains("monument")
        || lower.contains("torch")
        || lower.contains("pressure plate")
        || lower.contains("mini puzzle")
        || lower.contains("floating anemo")
    {
        return "puzzle".to_owned();
    }
    if label_id == 2
        || label_id == 3
        || label_id == 4
        || lower.contains("waypoint")
        || lower.contains("statue of the seven")
        || lower.contains("domain")
    {
        return "waypoint".to_owned();
    }
    "other".to_owned()
}

fn category_sort_rank(cat: &str) -> u8 {
    match cat {
        "oculus" => 0,
        "chest" => 1,
        "puzzle" => 2,
        "waypoint" => 3,
        _ => 4,
    }
}

pub fn list_pin_labels_from_disk(base_dir: &Path, map_id: i32) -> Vec<PinLabelSummaryDto> {
    let cache_file = base_dir
        .join("cache")
        .join(format!("pins_map_{map_id}.json"));
    let pins: Vec<MapPinEntry> = std::fs::read_to_string(&cache_file)
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default();

    let mut by_label: HashMap<i32, (String, String, usize)> = HashMap::new();
    for p in &pins {
        let entry = by_label
            .entry(p.label_id)
            .or_insert_with(|| (p.name.clone(), p.category.clone(), 0));
        entry.2 += 1;
    }

    let mut out: Vec<PinLabelSummaryDto> = by_label
        .into_iter()
        .map(|(label_id, (name, category, count))| PinLabelSummaryDto {
            label_id,
            name,
            category,
            count,
        })
        .collect();

    out.sort_by(|a, b| {
        category_sort_rank(&a.category)
            .cmp(&category_sort_rank(&b.category))
            .then_with(|| a.name.to_ascii_lowercase().cmp(&b.name.to_ascii_lowercase()))
    });
    out
}

pub fn has_cached_pins(base_dir: &Path, map_id: i32) -> bool {
    base_dir
        .join("cache")
        .join(format!("pins_map_{map_id}.json"))
        .is_file()
}

fn extract_img_srcs(html: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut rest = html;
    while let Some(pos) = rest.find("src=") {
        let after = &rest[pos + 4..];
        let mut chars = after.chars();
        let Some(quote) = chars.next() else {
            break;
        };
        if quote == '"' || quote == '\'' {
            let tail = chars.as_str();
            if let Some(end) = tail.find(quote) {
                let candidate = tail[..end].trim();
                if candidate.starts_with("https://") || candidate.starts_with("http://") {
                    out.push(candidate.to_owned());
                }
                rest = &tail[end + 1..];
                continue;
            }
        }
        rest = after;
    }
    out
}
