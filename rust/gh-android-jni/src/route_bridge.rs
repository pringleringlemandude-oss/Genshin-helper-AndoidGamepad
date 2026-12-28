//! Pure-Rust Farming Route bridge for Android (`.ghroute.json` import + 1-click TSP auto-route).
//!
//! Uses upstream `gh_core::route_doc` (`parse_route_auto`, `build_route_doc_from_pins`,
//! `save_route_to_library`, `list_saved_routes`, `load_saved_route`) without modifying upstream.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use crate::map_guide_bridge::MapGuideStore;
use gh_core::multimap::MultimapDb;
use gh_core::route_doc::{
    BuildRouteFromPinsOptions, RouteDocument, RoutePinInput, build_route_doc_from_pins,
    list_saved_routes, load_saved_route, parse_route_auto, save_route_to_library,
};
use gh_net::pin_guide::HoYoLABLabelCatalog;
use serde::Serialize;
use serde_json::Value;
use std::collections::HashSet;
use std::path::Path;

#[derive(Debug, Clone, Serialize)]
pub struct AndroidRouteStopDto {
    pub id: String,
    pub name: String,
    pub x: f64,
    pub y: f64,
    pub kind: String,
    pub label_id: i32,
    pub floor_id: Option<i32>,
    pub floor_name: String,
    pub is_underground: bool,
    pub note: String,
    pub img_url: String,
    pub section_idx: usize,
    pub section_name: String,
    pub section_color: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct AndroidRouteDto {
    pub ok: bool,
    pub error: Option<String>,
    pub filename: Option<String>,
    pub title: String,
    pub map_id: i32,
    pub map_name: String,
    pub total_sections: usize,
    pub stops: Vec<AndroidRouteStopDto>,
}

impl AndroidRouteDto {
    pub fn err(msg: impl Into<String>) -> Self {
        Self {
            ok: false,
            error: Some(msg.into()),
            filename: None,
            title: String::new(),
            map_id: 2,
            map_name: String::new(),
            total_sections: 0,
            stops: Vec::new(),
        }
    }

    pub fn from_doc(doc: &RouteDocument, filename: Option<String>) -> Self {
        let mut stops = Vec::new();
        for sec in &doc.sections {
            if sec.disabled {
                continue;
            }
            // Optionally prepend section anchor teleport if distinct from first stop
            if let Some(ref anchor) = sec.anchor_teleport {
                let first_same = sec.stops.first().is_some_and(|s| {
                    (s.lng - anchor.lng).hypot(s.lat - anchor.lat) < 25.0
                });
                if !first_same {
                    stops.push(AndroidRouteStopDto {
                        id: anchor
                            .point_id
                            .clone()
                            .unwrap_or_else(|| format!("tp_sec_{}", sec.index)),
                        name: format!("Teleport ({})", sec.name),
                        x: anchor.lng,
                        y: anchor.lat,
                        kind: "teleport".to_owned(),
                        label_id: anchor.label_id,
                        floor_id: anchor.floor_id.as_deref().and_then(|s| s.parse::<i32>().ok()),
                        floor_name: anchor.floor_name.clone(),
                        is_underground: anchor.is_underground,
                        note: format!("Teleport here to start {}", sec.name),
                        img_url: String::new(),
                        section_idx: sec.index,
                        section_name: sec.name.clone(),
                        section_color: sec.color.clone(),
                    });
                }
            }

            for st in &sec.stops {
                let id = st
                    .guide_pin_id
                    .clone()
                    .unwrap_or_else(|| st.id.clone());
                stops.push(AndroidRouteStopDto {
                    id,
                    name: if st.name.trim().is_empty() {
                        format!("Stop #{}", stops.len() + 1)
                    } else {
                        st.name.clone()
                    },
                    x: st.lng,
                    y: st.lat,
                    kind: st.kind.as_str().to_owned(),
                    label_id: st.label_id,
                    floor_id: st.floor_id.as_deref().and_then(|s| s.parse::<i32>().ok()),
                    floor_name: st.floor_name.clone(),
                    is_underground: st.is_underground,
                    note: st.note.clone(),
                    img_url: st.img_url.clone(),
                    section_idx: sec.index,
                    section_name: sec.name.clone(),
                    section_color: sec.color.clone(),
                });
            }
        }

        Self {
            ok: true,
            error: None,
            filename,
            title: doc.title.clone(),
            map_id: doc.map_id,
            map_name: HoYoLABLabelCatalog::get_map_name(doc.map_id, Some("en"), &doc.map_name),
            total_sections: doc.sections.len(),
            stops,
        }
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct SavedRouteItemDto {
    pub filename: String,
    pub title: String,
    pub map_id: i32,
    pub sections: usize,
    pub stops: usize,
}

/// Imports any PC Genshin-Helper `.ghroute.json` (or HoYoLAB/BetterGI route JSON),
/// saves it into `<base_dir>/routes/`, and returns flattened stops for Android overlays.
pub fn import_route_json(
    routes_dir: &Path,
    raw_json: &str,
    maps_db: &MultimapDb,
) -> AndroidRouteDto {
    let val: Value = match serde_json::from_str(raw_json) {
        Ok(v) => v,
        Err(e) => return AndroidRouteDto::err(format!("Invalid JSON: {e}")),
    };
    let doc = match parse_route_auto(&val, Some(maps_db)) {
        Ok(d) => d,
        Err(e) => return AndroidRouteDto::err(format!("Unsupported route format: {e}")),
    };
    let _ = std::fs::create_dir_all(routes_dir);
    let saved_name = save_route_to_library(routes_dir, &doc)
        .ok()
        .and_then(|p| p.file_name().map(|f| f.to_string_lossy().into_owned()));
    AndroidRouteDto::from_doc(&doc, saved_name)
}

/// Generates an optimized TSP farming route around `(start_x, start_y)` from currently tracked
/// uncollected pins using upstream `gh_core::route_doc::build_route_doc_from_pins`.
#[allow(clippy::too_many_arguments)]
pub fn generate_auto_route(
    routes_dir: &Path,
    map_guide: &MapGuideStore,
    maps_db: &MultimapDb,
    map_id: i32,
    filter_key: &str,
    start_x: f64,
    start_y: f64,
    max_stops: usize,
    exclude_ids_csv: &str,
) -> AndroidRouteDto {
    let exclude: HashSet<String> = exclude_ids_csv
        .split(',')
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_owned)
        .collect();

    let cap = max_stops.clamp(5, 80);
    // Search a generous 2,200 world-unit radius around the player (or entire map if coords missing)
    let (sx, sy, radius) = if start_x.is_finite() && start_y.is_finite() {
        (start_x, start_y, 2400.0)
    } else {
        (0.0, 0.0, 20_000.0)
    };

    let candidates = map_guide.query_nearby(map_id, sx, sy, radius, filter_key, cap * 3);
    let mut inputs: Vec<RoutePinInput> = Vec::new();
    for pin in candidates {
        if pin.is_waypoint || exclude.contains(&pin.id) {
            continue;
        }
        inputs.push(RoutePinInput {
            id: pin.id,
            lat: pin.y,
            lng: pin.x,
            name: pin.name,
            note: String::new(),
            label_id: pin.label_id,
            floor_id: pin.floor_id.map(|f| f.to_string()),
            floor_name: String::new(),
            is_underground: pin.floor_id.is_some_and(|f| f > 0),
            img_url: String::new(),
            icon_url: String::new(),
            is_custom: false,
        });
        if inputs.len() >= cap {
            break;
        }
    }

    if inputs.is_empty() {
        return AndroidRouteDto::err(
            "No uncollected matching pins found nearby. Sync pins or adjust Choose Pins first.",
        );
    }

    let title = format!("Auto Route ({} pins)", inputs.len());
    let opts = BuildRouteFromPinsOptions {
        optimize: true,
        cluster_by_teleport: true,
        max_stops_per_section: 20,
    };
    let doc = match build_route_doc_from_pins(&title, map_id, "android-tsp", &inputs, opts, Some(maps_db))
    {
        Ok(d) => d,
        Err(e) => return AndroidRouteDto::err(format!("Route solver failed: {e}")),
    };
    let _ = std::fs::create_dir_all(routes_dir);
    let saved_name = save_route_to_library(routes_dir, &doc)
        .ok()
        .and_then(|p| p.file_name().map(|f| f.to_string_lossy().into_owned()));
    AndroidRouteDto::from_doc(&doc, saved_name)
}

pub fn list_routes_dto(routes_dir: &Path) -> Vec<SavedRouteItemDto> {
    let Ok(list) = list_saved_routes(routes_dir) else {
        return Vec::new();
    };
    list.into_iter()
        .map(|m| SavedRouteItemDto {
            filename: m.filename,
            title: m.title,
            map_id: m.map_id,
            sections: m.section_count,
            stops: m.collectible_count,
        })
        .collect()
}

pub fn load_route_dto(
    routes_dir: &Path,
    filename: &str,
    maps_db: &MultimapDb,
) -> AndroidRouteDto {
    match load_saved_route(routes_dir, filename, Some(maps_db)) {
        Ok(doc) => AndroidRouteDto::from_doc(&doc, Some(filename.to_owned())),
        Err(e) => AndroidRouteDto::err(format!("Failed to load route: {e}")),
    }
}
