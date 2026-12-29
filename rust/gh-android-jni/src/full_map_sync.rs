//! Android Full-Screen Map (`M-Map`) open detection & anchor sync.
//!
//! Uses upstream `gh-cv::locator::MapLocator::locate_view_with_sift_fallback` +
//! `HybridMinimapTracker::set_map_m_anchor` without editing any upstream crate.
//!
//! Why Android needs its own slider + player-arrow sizing:
//! On Android 1080p handhelds (AYN Odin 2 Pro controller mode), Genshin draws the M-Map HUD
//! ~1.25x-1.40x larger than PC 1080p:
//! - Left zoom-slider diamond is ~30-33 px (vs PC 1080p's 23 px)
//! - Blue player arrow area is ~1,100-1,600 px^2 (exceeds PC 1080p's 928 px^2 cap in
//!   upstream `detect_player_arrow_sized`, causing "Player Arrow not found" even in unlocked areas!)
//!
//! By detecting the zoom slider and blue player arrow at Android's measured HUD scale and
//! registering the map view via upstream `locate_view_with_sift_fallback` (`is_confident()`),
//! we get accurate locks across Teyvat, Chasm, Enkanomiya, Remuria, and underground floors
//! while rejecting false locks in dark/unexplored fog.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use gh_core::frame::{FrameView, PixelFormat};
use gh_core::ui_layout::{inv_map_scale_1440, ui_scale_1440};
use gh_cv::image_io::{ImageReadMode, decode_image_bytes};
use gh_cv::locator::{MapLocator, ViewHint, ViewOptions, ViewRegistration};
use gh_cv::minimap_tracker::HybridMinimapTracker;
use gh_cv::ops::color::{bgr_to_gray, frame_view_to_bgr};
use gh_cv::ops::morph::draw_filled_convex_poly_u8;
use gh_cv::ops::ncc::{match_template_u8, min_max_loc_f32};
use gh_cv::ops::resize::{resize_u8, resize_u8_hwc};
use gh_cv::ops::{Interpolation, Point2i, TemplateMatchMode};
use gh_cv::zoom_slider::{
    RHO_MIN, RHO_SPAN, SCALE_T0_1440P, SCALE_T1_1440P, ZoomSliderDetector, ZoomSliderResult,
};
use gh_net::pin_guide::HoYoLABLabelCatalog;
use ndarray::{Array2, Array3, ArrayView3, Axis, s};
use serde::Serialize;
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Mutex, OnceLock};

const ZOOM_THUMB_TEMPLATE_PNG: &[u8] = include_bytes!("../../../assets/zoom_thumb_template.png");

const STD_SLIDER_STRICT_CCORR: f64 = 0.975;
const STD_SLIDER_STRICT_CCOEFF: f64 = 0.72;
const MOBILE_SLIDER_STRICT_CCORR: f64 = 0.975;
const MOBILE_SLIDER_STRICT_CCOEFF: f64 = 0.78;

/// Mobile HUD scale multipliers relative to PC's `ui_scale_1440`.
/// Verified on AYN Odin 2 Pro (1920x1080 controller & touch modes): `x1.18–x1.28` scores `0.994–0.996 / 0.946–0.975`!
/// Includes `1.08` for 16:10 Android tablets (e.g. Samsung Galaxy Tab S9 FE 2304x1440).
const MOBILE_SLIDER_SCALES: [f64; 5] = [1.28, 1.18, 1.08, 1.40, 1.52];

#[derive(Debug, Clone, Serialize)]
pub struct FullMapSyncSnapshot {
    pub map_open: bool,
    pub anchored: bool,
    pub already_synced: bool,
    pub map_id: Option<i32>,
    pub map_name: Option<String>,
    pub world_x: Option<f64>,
    pub world_y: Option<f64>,
    pub heading: Option<f64>,
    pub is_underground: bool,
    pub floor_id: Option<i32>,
    pub floor_name: String,
    pub slider_score: f64,
    pub slider_ccoeff: f64,
    pub slider_scale: f64,
    pub ratio_t: f64,
    pub arrow_detected: bool,
    pub candidates_count: usize,
    pub reason: Option<String>,
}

impl FullMapSyncSnapshot {
    fn closed(slider_score: f64, slider_ccoeff: f64) -> Self {
        Self {
            map_open: false,
            anchored: false,
            already_synced: false,
            map_id: None,
            map_name: None,
            world_x: None,
            world_y: None,
            heading: None,
            is_underground: false,
            floor_id: None,
            floor_name: String::new(),
            slider_score,
            slider_ccoeff,
            slider_scale: 0.0,
            ratio_t: f64::NAN,
            arrow_detected: false,
            candidates_count: 0,
            reason: None,
        }
    }
}

#[derive(Debug, Clone, Copy)]
struct DiamondTap {
    y: u16,
    x: u16,
    vb: [f64; 3],
    db: [f64; 3],
}

struct ScaledDiamondTemplate {
    tpl_h: usize,
    tpl_w: usize,
    tpl_gray: Array2<u8>,
    taps: Vec<DiamondTap>,
    n_f: f64,
    nb: f64,
    nbc: f64,
}

impl ScaledDiamondTemplate {
    fn build(size: usize) -> Arc<Self> {
        let base = base_thumb_template();
        let resized = if base.dim().0 == size && base.dim().1 == size {
            base.clone()
        } else {
            let interp = if size < base.dim().0 {
                Interpolation::Area
            } else {
                Interpolation::Linear
            };
            resize_u8_hwc(base.view(), size, size, interp).unwrap_or_else(|_| base.clone())
        };
        let (h, w, _) = resized.dim();
        let tpl_gray = bgr_to_gray(resized.view()).unwrap_or_else(|_| Array2::zeros((h, w)));

        let mut mask = Array2::<u8>::zeros((h, w));
        let pts = [
            Point2i { x: (w / 2) as i32, y: 0 },
            Point2i {
                x: (w.saturating_sub(1)) as i32,
                y: (h / 2) as i32,
            },
            Point2i {
                x: (w / 2) as i32,
                y: (h.saturating_sub(1)) as i32,
            },
            Point2i { x: 0, y: (h / 2) as i32 },
        ];
        draw_filled_convex_poly_u8(&mut mask, &pts, 255);

        let mut coords: Vec<(usize, usize, [f64; 3])> = Vec::new();
        let mut sum_b = 0.0f64;
        let mut sum_bb = 0.0f64;
        for y in 0..h {
            for x in 0..w {
                if mask[[y, x]] == 0 {
                    continue;
                }
                let vb = [
                    resized[[y, x, 0]] as f64,
                    resized[[y, x, 1]] as f64,
                    resized[[y, x, 2]] as f64,
                ];
                sum_b += vb[0] + vb[1] + vb[2];
                sum_bb += vb[0] * vb[0] + vb[1] * vb[1] + vb[2] * vb[2];
                coords.push((y, x, vb));
            }
        }
        let n_f = (coords.len() * 3).max(1) as f64;
        let mean_b = sum_b / n_f;
        let mut bc_sq = 0.0f64;
        let mut taps = Vec::with_capacity(coords.len());
        for (y, x, vb) in coords {
            let db = [vb[0] - mean_b, vb[1] - mean_b, vb[2] - mean_b];
            bc_sq += db[0] * db[0] + db[1] * db[1] + db[2] * db[2];
            taps.push(DiamondTap {
                y: y as u16,
                x: x as u16,
                vb,
                db,
            });
        }

        Arc::new(Self {
            tpl_h: h,
            tpl_w: w,
            tpl_gray,
            taps,
            n_f,
            nb: sum_bb.sqrt(),
            nbc: bc_sq.sqrt(),
        })
    }

    fn eval_masked_bgr(&self, roi: ArrayView3<'_, u8>, py0: usize, px0: usize) -> (f64, f64) {
        let (rh, rw, c) = roi.dim();
        if c < 3 || py0 + self.tpl_h > rh || px0 + self.tpl_w > rw || self.taps.is_empty() {
            return (0.0, 0.0);
        }
        let mut sum_a = 0.0f64;
        let mut sum_aa = 0.0f64;
        let mut sum_ab = 0.0f64;
        let mut ab_c = 0.0f64;

        let mut cur_y = usize::MAX;
        let mut row_slice: Option<&[u8]> = None;
        let mut cur_row = None;

        for tap in &self.taps {
            let y = py0 + tap.y as usize;
            let x = px0 + tap.x as usize;
            if y != cur_y {
                cur_y = y;
                let rv = roi.index_axis(Axis(0), y);
                row_slice = rv.to_slice();
                cur_row = Some(rv);
            }
            let (a0, a1, a2) = if let Some(rs) = row_slice {
                let off = x * c;
                (rs[off] as f64, rs[off + 1] as f64, rs[off + 2] as f64)
            } else {
                let rv = cur_row.expect("row view initialized");
                (rv[[x, 0]] as f64, rv[[x, 1]] as f64, rv[[x, 2]] as f64)
            };
            sum_a += a0 + a1 + a2;
            sum_aa += a0 * a0 + a1 * a1 + a2 * a2;
            sum_ab += a0 * tap.vb[0] + a1 * tap.vb[1] + a2 * tap.vb[2];
            ab_c += a0 * tap.db[0] + a1 * tap.db[1] + a2 * tap.db[2];
        }

        let na = sum_aa.sqrt();
        let ccorr = if na > 1e-3 && self.nb > 1e-3 {
            sum_ab / (na * self.nb)
        } else {
            0.0
        };
        let ac_sq = (sum_aa - (sum_a * sum_a) / self.n_f).max(0.0);
        let nac = ac_sq.sqrt();
        let ccoeff = if nac > 1e-3 && self.nbc > 1e-3 {
            ab_c / (nac * self.nbc)
        } else {
            0.0
        };
        (ccorr, ccoeff)
    }
}

fn base_thumb_template() -> &'static Array3<u8> {
    static BASE: OnceLock<Array3<u8>> = OnceLock::new();
    BASE.get_or_init(|| {
        decode_image_bytes(ZOOM_THUMB_TEMPLATE_PNG, ImageReadMode::Color)
            .ok()
            .and_then(|d| d.into_bgr().ok())
            .unwrap_or_else(|| Array3::from_elem((31, 31, 3), 83u8))
    })
}

fn cached_diamond_for_size(size: usize) -> Arc<ScaledDiamondTemplate> {
    static CACHE: OnceLock<Mutex<HashMap<usize, Arc<ScaledDiamondTemplate>>>> = OnceLock::new();
    let map = CACHE.get_or_init(|| Mutex::new(HashMap::new()));
    if let Ok(guard) = map.lock()
        && let Some(hit) = guard.get(&size)
    {
        return Arc::clone(hit);
    }
    let built = ScaledDiamondTemplate::build(size);
    if let Ok(mut guard) = map.lock() {
        if guard.len() >= 16 {
            guard.clear();
        }
        guard.insert(size, Arc::clone(&built));
    }
    built
}

/// Detects the Genshin Full-Screen Map zoom slider diamond across BOTH PC/tablet (1.0x)
/// and Android handheld/mobile (~1.18x–1.52x) HUD scales.
pub fn detect_android_zoom_slider(frame_bgr: ArrayView3<'_, u8>) -> Option<(ZoomSliderResult, f64)> {
    let (h, w, c) = frame_bgr.dim();
    if h < 480 || w < 800 || c < 3 {
        return None;
    }

    // 1. Try upstream standard PC/tablet detector first.
    if let Some(res) = ZoomSliderDetector::detect_slider(frame_bgr)
        && res.match_score >= STD_SLIDER_STRICT_CCORR
        && res.ccoeff >= STD_SLIDER_STRICT_CCOEFF
    {
        return Some((res, 1.0));
    }

    // 2. Multi-scale Android mobile/handheld left-edge scan (handles 16:9 Odin 2 Pro & 20:9 phones).
    let scale_ui = ui_scale_1440(w, h);
    let map_ratio = inv_map_scale_1440(h);
    let x_start = ((w as f64 * 0.008).floor() as usize).min(w);
    let x_end = ((w as f64 * 0.145).ceil() as usize).min(w);
    let y_start = ((h as f64 * 0.18).floor() as usize).min(h);
    let y_end = ((h as f64 * 0.72).ceil() as usize).min(h);
    if x_end <= x_start + 32 || y_end <= y_start + 32 {
        return None;
    }

    let roi = frame_bgr.slice(s![y_start..y_end, x_start..x_end, ..]);
    let roi_gray = bgr_to_gray(roi).ok()?;
    let (gi_h, gi_w) = roi_gray.dim();

    let mut best_mobile: Option<(ZoomSliderResult, f64, f64)> = None;
    for &mult in &MOBILE_SLIDER_SCALES {
        let tpl_sz = ((31.0 * scale_ui * mult).round() as usize).clamp(18, 64);
        if gi_h <= tpl_sz || gi_w <= tpl_sz {
            continue;
        }
        let tpl = cached_diamond_for_size(tpl_sz);
        let Ok(corr_map) = match_template_u8(
            roi_gray.view(),
            tpl.tpl_gray.view(),
            TemplateMatchMode::CcoeffNormed,
        ) else {
            continue;
        };
        let Ok((_, _, _, (px0, py0))) = min_max_loc_f32(corr_map.view()) else {
            continue;
        };
        let (ccorr, ccoeff) = tpl.eval_masked_bgr(roi, py0, px0);
        if ccorr < MOBILE_SLIDER_STRICT_CCORR || ccoeff < MOBILE_SLIDER_STRICT_CCOEFF {
            continue;
        }

        let thumb_cx = x_start as f64 + px0 as f64 + (tpl_sz as f64 / 2.0);
        let y_thumb_global = y_start as f64 + py0 as f64 + (tpl_sz as f64 / 2.0);

        // Verified on AYN Odin 2 Pro 1080p (both Controller & Touch modes):
        // The diamond thumb travels along the dark bar from y_top = 449 px (t=1.0) to
        // y_bot = 621 px (t=0.0). Scaling offsets by `scale_ui * (1440/1080)` preserves
        // exact 16:9 values while matching Unity CanvasScaler on 16:10 tablets (e.g. 2304x1440).
        let ui_1080_ratio = scale_ui * (1440.0 / 1080.0);
        let y_top_thumb = 0.5 * h as f64 - 91.0 * ui_1080_ratio;
        let y_bot_thumb = 0.5 * h as f64 + 81.0 * ui_1080_ratio;
        let travel_span = (y_bot_thumb - y_top_thumb).max(40.0);
        let ratio_t = ((y_bot_thumb - y_thumb_global) / travel_span).clamp(0.0, 1.0);
        let rho = RHO_MIN + ratio_t * RHO_SPAN;
        let total_span = travel_span / RHO_SPAN;
        let scale_1440p = SCALE_T0_1440P + (SCALE_T1_1440P - SCALE_T0_1440P) * ratio_t;
        let scale_current = scale_1440p * map_ratio;

        let res = ZoomSliderResult {
            success: true,
            found: true,
            ratio_t,
            rho,
            scale: scale_current,
            match_score: ccorr,
            score: ccorr,
            ccoeff,
            box_coords: [
                (thumb_cx - 22.0 * scale_ui * mult).round() as i32,
                (0.5 * h as f64 - 149.0 * scale_ui).round() as i32,
                (thumb_cx + 22.0 * scale_ui * mult).round() as i32,
                (0.5 * h as f64 + 148.0 * scale_ui).round() as i32,
            ],
            x_track: thumb_cx,
            y_thumb_global,
            total_span,
        };

        let rank = ccorr + 0.5 * ccoeff;
        if best_mobile
            .as_ref()
            .is_none_or(|(_, _, prev_rank)| rank > *prev_rank)
        {
            best_mobile = Some((res, mult, rank));
        }
    }

    best_mobile.map(|(res, mult, _)| (res, mult))
}

/// Pure-cyan BGR filter mirroring upstream `locator.rs::bgr_matches_arrow`
/// (HSV H in 87..=101, S >= 205, V >= 225) — uniquely selects Genshin's bright cyan player arrow
/// while ignoring lower-saturation teleport waypoints and terrain.
#[inline(always)]
fn bgr_is_player_arrow_cyan(b: u8, g: u8, r: u8) -> bool {
    let vmax = b.max(g).max(r);
    if vmax < 225 || vmax == r {
        return false;
    }
    let vmin = b.min(g).min(r);
    let diff = vmax - vmin;
    if diff == 0 {
        return false;
    }
    // S = 255 * diff / vmax >= 205  <=>  255 * diff >= 205 * vmax
    if (255u32 * diff as u32) < (205u32 * vmax as u32) {
        return false;
    }
    // OpenCV Hue in [0..179]; cyan is around 90..96 (where g and b are both high, r is tiny)
    let h_deg = if vmax == g {
        60.0 + 30.0 * ((b as f32 - r as f32) / diff as f32)
    } else {
        120.0 + 30.0 * ((r as f32 - g as f32) / diff as f32)
    };
    (87.0..=101.0).contains(&h_deg)
}

#[inline(always)]
fn bgr_is_yellow_compass(b: u8, g: u8, r: u8) -> bool {
    let vmax = b.max(g).max(r);
    if vmax < 200 || vmax == b {
        return false;
    }
    let vmin = b.min(g).min(r);
    let diff = vmax - vmin;
    if diff == 0 || (255u32 * diff as u32) < (140u32 * vmax as u32) {
        return false;
    }
    let h_deg = if vmax == r {
        let raw = 30.0 * ((g as f32 - b as f32) / diff as f32);
        if raw < 0.0 { raw + 180.0 } else { raw }
    } else {
        60.0 + 30.0 * ((b as f32 - r as f32) / diff as f32)
    };
    (18.0..=34.0).contains(&h_deg)
}

#[derive(Debug, Clone, Copy)]
struct DetectedArrow {
    px: f64,
    py: f64,
    heading: f64,
    area: usize,
    bw: usize,
    bh: usize,
}

/// Detects Genshin's bright cyan player arrow on the Full-Screen Map across BOTH PC (1.0x)
/// and Android handheld/mobile (~1.18x-1.60x) HUD scales.
fn detect_android_player_arrow(
    frame_bgr: ArrayView3<'_, u8>,
    slider_scale: f64,
) -> Option<DetectedArrow> {
    let (h, w, c) = frame_bgr.dim();
    if h < 480 || w < 800 || c < 3 {
        return None;
    }

    let base_su = ui_scale_1440(w, h);
    let eff_mult = slider_scale.clamp(0.95, 1.65);
    let su = base_su * eff_mult;
    let sf = su * su;

    // Generous bounds around PC & Android HUD scales (at 1080p x1.28: su=0.96 -> area 240..2800, dim 12..82)
    let min_area = (260.0 * base_su * base_su).max(120.0) as usize;
    let max_area = (3000.0 * sf).max(1800.0) as usize;
    let min_dim = (14.0 * base_su).max(10.0) as usize;
    let max_dim = (72.0 * su).max(56.0) as usize;

    // Mask out top/bottom HUD bars, top-left info banner, and bottom-right legend.
    let y_top = (h as f64 * 0.11) as usize;
    let y_bot = (h as f64 * 0.91) as usize;
    let c1_x1 = (w as f64 * 0.23) as usize;
    let c1_y1 = (h as f64 * 0.44) as usize;
    let c2_x0 = (w as f64 * 0.80) as usize;
    let c2_y0 = (h as f64 * 0.78) as usize;

    let mut mask = vec![0u8; h * w];
    let mut seed_rows = Vec::new();
    for y in y_top..y_bot {
        let x0 = if y < c1_y1 { c1_x1 } else { 0 };
        let x1 = if y >= c2_y0 { c2_x0 } else { w };
        let row_off = y * w;
        let mut any = false;
        for x in x0..x1 {
            let b = frame_bgr[[y, x, 0]];
            let g = frame_bgr[[y, x, 1]];
            let r = frame_bgr[[y, x, 2]];
            if bgr_is_player_arrow_cyan(b, g, r) {
                mask[row_off + x] = 1;
                any = true;
            }
        }
        if any {
            seed_rows.push(y);
        }
    }
    if seed_rows.is_empty() {
        return None;
    }

    let r_out = (75.0 * su).round() as isize;
    let r22_sq = 22.0 * 22.0 * sf;
    let r38_sq = 38.0 * 38.0 * sf;
    let r44_sq = 44.0 * 44.0 * sf;
    let r74_sq = 74.0 * 74.0 * sf;
    let yel_thresh = ((40.0 * sf) as usize).max(22);

    let mut queue: VecDeque<(usize, usize)> = VecDeque::with_capacity(512);
    let mut pts: Vec<(usize, usize)> = Vec::with_capacity(512);
    let mut best: Option<(DetectedArrow, f64)> = None;
    let center_x = w as f64 * 0.5;
    let center_y = h as f64 * 0.5;

    for y0 in seed_rows {
        let row_off = y0 * w;
        for x0 in 0..w {
            if mask[row_off + x0] != 1 {
                continue;
            }
            mask[row_off + x0] = 2;
            queue.clear();
            pts.clear();
            queue.push_back((x0, y0));

            let mut min_x = x0;
            let mut max_x = x0;
            let mut min_y = y0;
            let mut max_y = y0;
            let mut sum_x = 0.0f64;
            let mut sum_y = 0.0f64;

            while let Some((cx, cy)) = queue.pop_front() {
                pts.push((cx, cy));
                sum_x += cx as f64;
                sum_y += cy as f64;
                if cx < min_x {
                    min_x = cx;
                }
                if cx > max_x {
                    max_x = cx;
                }
                if cy < min_y {
                    min_y = cy;
                }
                if cy > max_y {
                    max_y = cy;
                }
                // 8-connected neighbors (handles slight anti-aliasing splits on Android)
                let ny0 = cy.saturating_sub(1);
                let ny1 = (cy + 1).min(h - 1);
                let nx0 = cx.saturating_sub(1);
                let nx1 = (cx + 1).min(w - 1);
                for ny in ny0..=ny1 {
                    let n_off = ny * w;
                    for nx in nx0..=nx1 {
                        if mask[n_off + nx] == 1 {
                            mask[n_off + nx] = 2;
                            queue.push_back((nx, ny));
                        }
                    }
                }
            }

            let area = pts.len();
            if area < min_area || area > max_area {
                continue;
            }
            let bw = max_x - min_x + 1;
            let bh = max_y - min_y + 1;
            if bw < min_dim || bw > max_dim || bh < min_dim || bh > max_dim {
                continue;
            }
            let aspect = (bw.max(bh) as f64) / (bw.min(bh).max(1) as f64);
            if aspect > 1.95 {
                continue;
            }
            // A filled chevron/triangle fills ~30%-75% of its bounding box
            let fill = area as f64 / ((bw * bh).max(1) as f64);
            if !(0.22..=0.85).contains(&fill) {
                continue;
            }

            let ccx = sum_x / area as f64;
            let ccy = sum_y / area as f64;

            // Reject edge-of-screen off-map compass badges (dark disc + yellow pointer ring)
            let sx0 = ((ccx as isize) - r_out).max(0) as usize;
            let sx1 = ((ccx as isize) + r_out + 1).min(w as isize) as usize;
            let sy0 = ((ccy as isize) - r_out).max(0) as usize;
            let sy1 = ((ccy as isize) + r_out + 1).min(h as isize) as usize;
            let mut dark_cnt = 0usize;
            let mut disc_cnt = 0usize;
            let mut yel_cnt = 0usize;
            let mut bright_disc_cnt = 0usize;
            for sy in sy0..sy1 {
                let dy = sy as f64 - ccy;
                let dy2 = dy * dy;
                for sx in sx0..sx1 {
                    let dx = sx as f64 - ccx;
                    let d2 = dx * dx + dy2;
                    if d2 >= r22_sq && d2 <= r38_sq {
                        let b = frame_bgr[[sy, sx, 0]];
                        let g = frame_bgr[[sy, sx, 1]];
                        let r = frame_bgr[[sy, sx, 2]];
                        let v = b.max(g).max(r);
                        disc_cnt += 1;
                        if v < 65 {
                            dark_cnt += 1;
                        }
                        if v > 85 {
                            bright_disc_cnt += 1;
                        }
                    } else if d2 >= r44_sq && d2 <= r74_sq {
                        let b = frame_bgr[[sy, sx, 0]];
                        let g = frame_bgr[[sy, sx, 1]];
                        let r = frame_bgr[[sy, sx, 2]];
                        if bgr_is_yellow_compass(b, g, r) {
                            yel_cnt += 1;
                        }
                    }
                }
            }
            if disc_cnt > 0 {
                let dark_frac = dark_cnt as f64 / disc_cnt as f64;
                let bright_frac = bright_disc_cnt as f64 / disc_cnt as f64;
                if (dark_frac >= 0.70 && bright_frac <= 0.12)
                    || (dark_frac >= 0.55 && yel_cnt >= yel_thresh)
                {
                    continue;
                }
            }

            // Estimate heading from centroid to the farthest vertex (the tip of the arrow)
            let mut tip_x = ccx;
            let mut tip_y = ccy;
            let mut max_d2 = 0.0f64;
            for &(px, py) in &pts {
                let dx = px as f64 - ccx;
                let dy = py as f64 - ccy;
                let d2 = dx * dx + dy * dy;
                if d2 > max_d2 {
                    max_d2 = d2;
                    tip_x = px as f64;
                    tip_y = py as f64;
                }
            }
            // Genshin compass heading: 0 = North (-Y), 90 = East (+X)
            let heading = ((tip_x - ccx).atan2(-(tip_y - ccy)).to_degrees() + 360.0) % 360.0;

            let dist_center = (ccx - center_x).hypot(ccy - center_y);
            let cand = DetectedArrow {
                px: ccx,
                py: ccy,
                heading,
                area,
                bw,
                bh,
            };
            if best.as_ref().is_none_or(|(_, d)| dist_center < *d) {
                best = Some((cand, dist_center));
            }
        }
    }

    best.map(|(a, _)| a)
}

fn compute_center_thumb(frame_bgr: ArrayView3<'_, u8>) -> Option<Array2<u8>> {
    let (h, w, _) = frame_bgr.dim();
    let y0 = (0.25 * h as f64) as usize;
    let y1 = (0.75 * h as f64) as usize;
    let x0 = (0.25 * w as f64) as usize;
    let x1 = (0.75 * w as f64) as usize;
    if y1 <= y0 || x1 <= x0 {
        return None;
    }
    let gray = bgr_to_gray(frame_bgr.slice(s![y0..y1, x0..x1, ..])).ok()?;
    resize_u8(gray.view(), 64, 36, Interpolation::Area).ok()
}

fn mean_absdiff(a: &Array2<u8>, b: &Array2<u8>) -> f64 {
    if a.dim() != b.dim() || a.is_empty() {
        return 0.0;
    }
    let sum: u64 = a.iter().zip(b.iter()).map(|(&x, &y)| x.abs_diff(y) as u64).sum();
    sum as f64 / a.len() as f64
}

pub struct AndroidFullMapSync {
    is_open: bool,
    synced_this_open: bool,
    prev_thumb: Option<Array2<u8>>,
    stable_checks: usize,
    attempts_this_open: usize,
    last_attempt_ts: f64,
}

impl Default for AndroidFullMapSync {
    fn default() -> Self {
        Self::new()
    }
}

impl AndroidFullMapSync {
    pub fn new() -> Self {
        Self {
            is_open: false,
            synced_this_open: false,
            prev_thumb: None,
            stable_checks: 0,
            attempts_this_open: 0,
            last_attempt_ts: 0.0,
        }
    }

    /// Resets session latch (called when minimap becomes visible again in normal gameplay).
    pub fn reset(&mut self) {
        self.is_open = false;
        self.synced_this_open = false;
        self.prev_thumb = None;
        self.stable_checks = 0;
        self.attempts_this_open = 0;
        self.last_attempt_ts = 0.0;
    }

    /// Processes a full-screen RGBA8888 frame (throttled ~1.5 Hz only while minimap is hidden).
    pub fn step_rgba(
        &mut self,
        width: u32,
        height: u32,
        stride: usize,
        rgba_bytes: &[u8],
        timestamp_sec: f64,
        current_map_id: Option<i32>,
        locator: &MapLocator,
        tracker: &mut HybridMinimapTracker,
    ) -> Result<FullMapSyncSnapshot, String> {
        let view = FrameView {
            width,
            height,
            stride,
            format: PixelFormat::Rgba8,
            data: rgba_bytes,
        };
        let frame_bgr = frame_view_to_bgr(view).map_err(|e| format!("RGBA->BGR failed: {e}"))?;
        Ok(self.step_bgr(frame_bgr.view(), timestamp_sec, current_map_id, locator, tracker))
    }

    pub fn step_bgr(
        &mut self,
        frame_bgr: ArrayView3<'_, u8>,
        timestamp_sec: f64,
        current_map_id: Option<i32>,
        locator: &MapLocator,
        tracker: &mut HybridMinimapTracker,
    ) -> FullMapSyncSnapshot {
        let Some((slider_res, slider_scale)) = detect_android_zoom_slider(frame_bgr) else {
            self.reset();
            return FullMapSyncSnapshot::closed(0.0, 0.0);
        };

        let slider_score = slider_res.match_score;
        let slider_ccoeff = slider_res.ccoeff;
        let slider_ratio_t = slider_res.ratio_t;

        let thumb = compute_center_thumb(frame_bgr);
        let diff = match (&thumb, &self.prev_thumb) {
            (Some(t), Some(pt)) => mean_absdiff(t, pt),
            _ => 99.0,
        };
        self.prev_thumb = thumb;

        if !self.is_open {
            self.is_open = true;
            self.synced_this_open = false;
            self.stable_checks = 0;
            self.attempts_this_open = 0;
            self.last_attempt_ts = 0.0;
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: None,
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: false,
                candidates_count: 0,
                reason: Some("settling".to_owned()),
            };
        }

        if self.synced_this_open {
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: true,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: None,
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: false,
                candidates_count: 0,
                reason: Some("already_synced".to_owned()),
            };
        }

        if diff > 5.5 {
            self.stable_checks = 0;
            self.attempts_this_open = 0;
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: None,
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: false,
                candidates_count: 0,
                reason: Some("panning".to_owned()),
            };
        }

        self.stable_checks += 1;
        let now_ts = if timestamp_sec.is_finite() && timestamp_sec > 0.0 {
            timestamp_sec
        } else {
            self.last_attempt_ts + 1.0
        };
        if self.attempts_this_open >= 3 || (now_ts - self.last_attempt_ts) < 0.85 {
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: None,
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: false,
                candidates_count: 0,
                reason: Some("cooldown".to_owned()),
            };
        }

        self.attempts_this_open += 1;
        self.last_attempt_ts = now_ts;

        // Step 1: Detect the blue player arrow using Android's measured HUD scale!
        let Some(arrow) = detect_android_player_arrow(frame_bgr, slider_scale) else {
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: None,
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: false,
                candidates_count: 0,
                reason: Some("player_arrow_not_visible".to_owned()),
            };
        };

        // Step 2: Register the Full-Screen Map view via upstream `locate_view_with_sift_fallback`.
        // Priority:
        // 1) If already inside an isolated submap (e.g. Chasm=9, Enkanomiya=7), test that submap first.
        // 2) Otherwise test `ViewHint::None` (Teyvat + fallback).
        // 3) If Map 2 (Teyvat) matched with weak terrain (`terrain_score < 0.38`), challenge it
        //    head-to-head against isolated submaps (Chasm=9, Enkanomiya=7, Remuria=34, Mountain=36,
        //    Temple=37, Nod-Krai=40) so Chasm never misreads as Natlan/Teyvat!
        let opts = ViewOptions {
            allow_terrain_only: true,
            translation_votes: true,
        };
        let mut reg: Option<ViewRegistration> = None;
        if let Some(cur_mid) = current_map_id
            && cur_mid != 2
        {
            let sub_try = locator.locate_view_with_sift_fallback(
                frame_bgr,
                Some(&slider_res),
                ViewHint::Map(cur_mid),
                opts,
            );
            if sub_try.as_ref().is_some_and(ViewRegistration::is_confident) {
                reg = sub_try;
            }
        }

        if reg.is_none() {
            reg = locator.locate_view_with_sift_fallback(
                frame_bgr,
                Some(&slider_res),
                ViewHint::None,
                opts,
            );
        }

        // Submap head-to-head challenge when Teyvat (Map 2) has weak terrain alignment
        let needs_submap_challenge = reg
            .as_ref()
            .is_some_and(|r| r.map_id == 2 && r.terrain_score < 0.38);
        if needs_submap_challenge {
            let base_ts = reg.as_ref().map_or(0.0, |r| r.terrain_score);
            let base_inl = reg.as_ref().map_or(0, |r| r.inliers_count);
            let mut best_sub: Option<ViewRegistration> = None;
            for sub_mid in [9, 7, 34, 36, 37, 40] {
                if let Some(cand) = locator.locate_view_with_sift_fallback(
                    frame_bgr,
                    Some(&slider_res),
                    ViewHint::Map(sub_mid),
                    opts,
                ) && cand.is_confident()
                    && cand.terrain_score >= base_ts + 0.12
                    && (cand.inliers_count >= 3 || cand.terrain_score >= 0.45)
                {
                    let better = best_sub.as_ref().is_none_or(|prev| {
                        cand.terrain_score > prev.terrain_score + 0.03
                            || (cand.terrain_score >= prev.terrain_score - 0.03
                                && cand.inliers_count > prev.inliers_count)
                    });
                    if better && (cand.inliers_count + 2 >= base_inl || cand.terrain_score >= 0.50) {
                        best_sub = Some(cand);
                    }
                }
            }
            if let Some(winner) = best_sub {
                reg = Some(winner);
            }
        }

        // Pass 2: true scale-free fallback if Android's slider scale differed slightly.
        if !reg.as_ref().is_some_and(ViewRegistration::is_confident) {
            let scale_free = ZoomSliderResult {
                ratio_t: f64::NAN,
                rho: f64::NAN,
                scale: f64::NAN,
                ..slider_res.clone()
            };
            let pass2 = locator.locate_view_with_sift_fallback(
                frame_bgr,
                Some(&scale_free),
                ViewHint::None,
                opts,
            );
            if pass2.as_ref().is_some_and(ViewRegistration::is_confident) {
                reg = pass2;
            } else if reg.is_none() {
                reg = pass2;
            }
        }
        gh_cv::locator::release_thread_scratch();

        let Some(view_reg) = reg else {
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: None,
                map_name: None,
                world_x: None,
                world_y: None,
                heading: Some(arrow.heading),
                is_underground: false,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: true,
                candidates_count: 0,
                reason: Some(format!(
                    "view_unregistered(arrow={}x{},a={})",
                    arrow.bw, arrow.bh, arrow.area
                )),
            };
        };

        // Confidence gate: prevents fake teleports on dark/unexplored fog maps!
        if !view_reg.is_confident() {
            return FullMapSyncSnapshot {
                map_open: true,
                anchored: false,
                already_synced: false,
                map_id: Some(view_reg.map_id),
                map_name: None,
                world_x: None,
                world_y: None,
                heading: Some(arrow.heading),
                is_underground: view_reg.is_underground,
                floor_id: None,
                floor_name: String::new(),
                slider_score,
                slider_ccoeff,
                slider_scale,
                ratio_t: slider_ratio_t,
                arrow_detected: true,
                candidates_count: view_reg.candidates_count,
                reason: Some(format!(
                    "low_conf(inl={},ts={:.2},cands={},arrow={}x{},a={})",
                    view_reg.inliers_count,
                    view_reg.terrain_score,
                    view_reg.candidates_count,
                    arrow.bw,
                    arrow.bh,
                    arrow.area
                )),
            };
        }

        // Step 3: Project the detected player arrow pixel into world coordinates!
        let (wx, wy) = view_reg.screen_to_world(arrow.px, arrow.py);
        let map_id = view_reg.map_id;
        let raw_name = locator
            .multimap_db_arc()
            .map(map_id)
            .map(|m| m.name.clone())
            .unwrap_or_default();
        let map_name = Some(HoYoLABLabelCatalog::get_map_name(
            map_id,
            Some("en"),
            &raw_name,
        ));

        let layer_info = locator.detect_layers_universal(frame_bgr);
        let is_ug = view_reg.is_underground || layer_info.is_underground;
        let (floor_id, floor_name) = if is_ug {
            if let Some((fid_str, fname)) =
                locator.infer_unique_underground_floor(map_id, wy, wx, 25.0)
            {
                let fid = fid_str.parse::<i32>().ok();
                let label = if !fname.is_empty() {
                    fname
                } else if !layer_info.floor_name.is_empty() {
                    layer_info.floor_name.clone()
                } else {
                    "B1".to_owned()
                };
                (fid, label)
            } else {
                let label = if !layer_info.floor_name.is_empty() {
                    layer_info.floor_name.clone()
                } else {
                    "B1".to_owned()
                };
                (None, label)
            }
        } else {
            (None, "G".to_owned())
        };

        let _ = tracker.set_map_m_anchor(
            map_id,
            wx,
            wy,
            is_ug,
            floor_id,
            &floor_name,
            Some(now_ts),
        );
        self.synced_this_open = true;

        FullMapSyncSnapshot {
            map_open: true,
            anchored: true,
            already_synced: false,
            map_id: Some(map_id),
            map_name,
            world_x: Some(wx),
            world_y: Some(wy),
            heading: Some(arrow.heading),
            is_underground: is_ug,
            floor_id,
            floor_name,
            slider_score,
            slider_ccoeff,
            slider_scale,
            ratio_t: slider_ratio_t,
            arrow_detected: true,
            candidates_count: view_reg.candidates_count,
            reason: None,
        }
    }
}
