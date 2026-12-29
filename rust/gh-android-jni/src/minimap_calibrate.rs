//! Automatic top-left minimap crop calibration for arbitrary Android resolutions,
//! aspect ratios (16:9 Odin 2 Pro, 16:10 Samsung Tab S9 FE, 20:9 phones), and
//! Touch vs Controller HUD layouts.
//!
//! Two-stage pure-Rust detector:
//! 1. Finds candidate pastel-cyan player-arrow blobs inside the top-left quadrant.
//! 2. Sweeps circular radii around each candidate center, scoring the bright metallic
//!    minimap rim ridge (skipping the top-left Paimon arc 185°..260°), then refines
//!    `(cx, cy, radius)` to 1-pixel precision.

#![cfg_attr(not(target_os = "android"), allow(dead_code))]

use gh_core::frame::FrameView;
use gh_cv::ops::color::frame_view_to_bgr;
use ndarray::ArrayView3;
use serde::Serialize;
use std::collections::VecDeque;

#[derive(Debug, Clone, Serialize)]
pub struct MinimapCalibrationResult {
    pub ok: bool,
    pub crop_x: i32,
    pub crop_y: i32,
    pub crop_size: i32,
    pub center_x: i32,
    pub center_y: i32,
    pub radius: i32,
    pub ridge_score: f64,
    pub arrow_pixels: usize,
    pub screen_w: usize,
    pub screen_h: usize,
    pub reason: Option<String>,
}

impl MinimapCalibrationResult {
    fn fail(w: usize, h: usize, reason: &str) -> Self {
        Self {
            ok: false,
            crop_x: 0,
            crop_y: 0,
            crop_size: 0,
            center_x: 0,
            center_y: 0,
            radius: 0,
            ridge_score: 0.0,
            arrow_pixels: 0,
            screen_w: w,
            screen_h: h,
            reason: Some(reason.to_owned()),
        }
    }
}

/// Pastel sky-cyan filter matching Genshin's in-game minimap player arrow
/// across both Controller and Touch HUD modes (measured R~90..155, G~185..245, B~200..255).
#[inline(always)]
fn bgr_is_minimap_arrow_cyan(b: u8, g: u8, r: u8) -> bool {
    b >= 190
        && g >= 175
        && (b as i32 - r as i32) >= 65
        && (g as i32 - r as i32) >= 55
        && b as i32 >= g as i32 - 18
}

#[inline(always)]
fn pixel_luma(frame_bgr: ArrayView3<'_, u8>, x: usize, y: usize) -> f64 {
    let b = frame_bgr[[y, x, 0]] as f64;
    let g = frame_bgr[[y, x, 1]] as f64;
    let r = frame_bgr[[y, x, 2]] as f64;
    0.299 * r + 0.587 * g + 0.114 * b
}

struct CyanCluster {
    cx: i32,
    cy: i32,
    area: usize,
}

fn find_top_left_arrow_candidates(frame_bgr: ArrayView3<'_, u8>) -> Vec<CyanCluster> {
    let (h, w, _) = frame_bgr.dim();
    let x0 = ((w as f64 * 0.02).floor() as usize).min(w);
    let x1 = ((w as f64 * 0.36).ceil() as usize).min(w);
    let y0 = ((h as f64 * 0.01).floor() as usize).min(h);
    let y1 = ((h as f64 * 0.38).ceil() as usize).min(h);
    if x1 <= x0 + 32 || y1 <= y0 + 32 {
        return Vec::new();
    }

    let rw = x1 - x0;
    let rh = y1 - y0;
    let mut mask = vec![0u8; rw * rh];
    for ry in 0..rh {
        let sy = y0 + ry;
        let row_off = ry * rw;
        for rx in 0..rw {
            let sx = x0 + rx;
            let b = frame_bgr[[sy, sx, 0]];
            let g = frame_bgr[[sy, sx, 1]];
            let r = frame_bgr[[sy, sx, 2]];
            if bgr_is_minimap_arrow_cyan(b, g, r) {
                mask[row_off + rx] = 1;
            }
        }
    }

    let frame_area = (w * h) as f64;
    let min_area = ((frame_area * 0.00005).round() as usize).max(45);
    let max_area = ((frame_area * 0.0045).round() as usize).max(4500);

    let mut visited = vec![false; rw * rh];
    let mut queue = VecDeque::with_capacity(512);
    let mut clusters = Vec::new();

    for ry in 0..rh {
        for rx in 0..rw {
            let start = ry * rw + rx;
            if mask[start] == 0 || visited[start] {
                continue;
            }
            visited[start] = true;
            queue.clear();
            queue.push_back((rx, ry));

            let mut area = 0usize;
            let mut sum_x = 0usize;
            let mut sum_y = 0usize;
            let mut min_x = rx;
            let mut max_x = rx;
            let mut min_y = ry;
            let mut max_y = ry;

            while let Some((cx, cy)) = queue.pop_front() {
                area += 1;
                sum_x += cx;
                sum_y += cy;
                if cx < min_x { min_x = cx; }
                if cx > max_x { max_x = cx; }
                if cy < min_y { min_y = cy; }
                if cy > max_y { max_y = cy; }

                // 8-connected with 2-px bridge tolerance to stay intact across the dark arrow outline
                for dy in -2i32..=2 {
                    let ny = cy as i32 + dy;
                    if ny < 0 || ny >= rh as i32 {
                        continue;
                    }
                    let nyu = ny as usize;
                    for dx in -2i32..=2 {
                        if dx == 0 && dy == 0 {
                            continue;
                        }
                        let nx = cx as i32 + dx;
                        if nx < 0 || nx >= rw as i32 {
                            continue;
                        }
                        let nxu = nx as usize;
                        let idx = nyu * rw + nxu;
                        if mask[idx] != 0 && !visited[idx] {
                            visited[idx] = true;
                            queue.push_back((nxu, nyu));
                        }
                    }
                }
            }

            if area < min_area || area > max_area {
                continue;
            }
            let bw = (max_x - min_x + 1) as f64;
            let bh = (max_y - min_y + 1) as f64;
            let aspect = (bw / bh).max(bh / bw);
            if aspect > 2.6 {
                continue;
            }

            let center_x = x0 as i32 + (sum_x / area) as i32;
            let center_y = y0 as i32 + (sum_y / area) as i32;
            clusters.push(CyanCluster {
                cx: center_x,
                cy: center_y,
                area,
            });
        }
    }

    clusters.sort_by(|a, b| b.area.cmp(&a.area));
    clusters.truncate(4);
    clusters
}

fn score_minimap_rim_ridge(
    frame_bgr: ArrayView3<'_, u8>,
    cx: i32,
    cy: i32,
    radius: i32,
    trig: &[(f64, f64)],
) -> (f64, f64) {
    let (h, w, _) = frame_bgr.dim();
    let wi = w as i32;
    let hi = h as i32;
    let d = ((radius as f64 * 0.032).round() as i32).clamp(3, 7);
    let rf = radius as f64;
    let r_in = (radius - d) as f64;
    let r_out = (radius + d) as f64;

    if cx - radius - d < 0 || cy - radius - d < 0 || cx + radius + d >= wi || cy + radius + d >= hi {
        return (0.0, 0.0);
    }

    let mut ridge_hits = 0usize;
    let mut contrast_sum = 0.0f64;
    let mut total = 0usize;

    for &(ca, sa) in trig {
        let x0 = (cx as f64 + rf * ca).round() as i32;
        let y0 = (cy as f64 + rf * sa).round() as i32;
        let x_in = (cx as f64 + r_in * ca).round() as i32;
        let y_in = (cy as f64 + r_in * sa).round() as i32;
        let x_out = (cx as f64 + r_out * ca).round() as i32;
        let y_out = (cy as f64 + r_out * sa).round() as i32;

        if x_in < 0 || y_in < 0 || x_out < 0 || y_out < 0
            || x_in >= wi || y_in >= hi || x_out >= wi || y_out >= hi
            || x0 < 0 || y0 < 0 || x0 >= wi || y0 >= hi
        {
            continue;
        }

        let l0 = pixel_luma(frame_bgr, x0 as usize, y0 as usize);
        let l_in = pixel_luma(frame_bgr, x_in as usize, y_in as usize);
        let l_out = pixel_luma(frame_bgr, x_out as usize, y_out as usize);

        let d_in = l0 - l_in;
        let d_out = l0 - l_out;
        if d_in >= 14.0 && d_out >= 7.0 {
            ridge_hits += 1;
            contrast_sum += d_in.min(d_out).min(70.0);
        }
        total += 1;
    }

    if total < 40 {
        return (0.0, 0.0);
    }
    let frac = ridge_hits as f64 / total as f64;
    let mean_contrast = contrast_sum / (total as f64 * 70.0);
    (frac, frac + 0.18 * mean_contrast)
}

/// Auto-calibrates the top-left minimap crop square from a single full-screen gameplay frame.
pub fn auto_calibrate_minimap(frame: FrameView<'_>) -> MinimapCalibrationResult {
    let w = frame.width as usize;
    let h = frame.height as usize;
    if w < 640 || h < 360 {
        return MinimapCalibrationResult::fail(w, h, "frame_too_small");
    }
    let Ok(frame_bgr) = frame_view_to_bgr(frame) else {
        return MinimapCalibrationResult::fail(w, h, "pixel_convert_failed");
    };

    let candidates = find_top_left_arrow_candidates(frame_bgr.view());
    if candidates.is_empty() {
        return MinimapCalibrationResult::fail(
            w,
            h,
            "no_cyan_arrow_found — stand in open world with minimap visible",
        );
    }

    // Precompute 96 rim angles skipping the top-left Paimon overlap arc (185°..260°).
    let mut trig = Vec::with_capacity(80);
    for a in 0..96 {
        let deg = a as f64 * (360.0 / 96.0);
        if (185.0..=260.0).contains(&deg) {
            continue;
        }
        let rad = deg.to_radians();
        trig.push((rad.cos(), rad.sin()));
    }

    let min_dim = w.min(h) as f64;
    let r_min = ((min_dim * 0.075).round() as i32).max(52);
    let r_max = ((min_dim * 0.175).round() as i32).min(275);

    let mut best_rank = -1.0f64;
    let mut best_frac = 0.0f64;
    let mut best_cx = 0i32;
    let mut best_cy = 0i32;
    let mut best_r = 0i32;
    let mut best_area = 0usize;

    // Stage 1: Coarse sweep around each candidate cyan arrow centroid.
    for cand in &candidates {
        let mut cy = cand.cy - 12;
        while cy <= cand.cy + 12 {
            let mut cx = cand.cx - 12;
            while cx <= cand.cx + 12 {
                let mut r = r_min;
                while r <= r_max {
                    if r < cy && r < cx {
                        let (frac, rank) = score_minimap_rim_ridge(frame_bgr.view(), cx, cy, r, &trig);
                        if rank > best_rank {
                            best_rank = rank;
                            best_frac = frac;
                            best_cx = cx;
                            best_cy = cy;
                            best_r = r;
                            best_area = cand.area;
                        }
                    }
                    r += 2;
                }
                cx += 3;
            }
            cy += 3;
        }
    }

    if best_r <= 0 || best_frac < 0.24 {
        return MinimapCalibrationResult::fail(
            w,
            h,
            "weak_minimap_rim — open Genshin gameplay (not menu/map) and try again",
        );
    }

    // Stage 2: 1-pixel fine refinement around the coarse winner.
    let c0x = best_cx;
    let c0y = best_cy;
    let r0 = best_r;
    for cy in (c0y - 3)..=(c0y + 3) {
        for cx in (c0x - 3)..=(c0x + 3) {
            for r in (r0 - 3).max(r_min)..=(r0 + 3).min(r_max) {
                let (frac, rank) = score_minimap_rim_ridge(frame_bgr.view(), cx, cy, r, &trig);
                if rank > best_rank {
                    best_rank = rank;
                    best_frac = frac;
                    best_cx = cx;
                    best_cy = cy;
                    best_r = r;
                }
            }
        }
    }

    if best_frac < 0.28 {
        return MinimapCalibrationResult::fail(
            w,
            h,
            "weak_minimap_rim — move camera to less cluttered background and try again",
        );
    }

    // Add +1 px outer margin around the rim ridge peak (verified: ridge=134 -> crop_size=270).
    let outer_r = best_r + 1;
    let crop_size = (outer_r * 2).clamp(120, 560);
    let crop_x = (best_cx - outer_r).clamp(0, (w as i32 - crop_size).max(0));
    let crop_y = (best_cy - outer_r).clamp(0, (h as i32 - crop_size).max(0));

    MinimapCalibrationResult {
        ok: true,
        crop_x,
        crop_y,
        crop_size,
        center_x: best_cx,
        center_y: best_cy,
        radius: outer_r,
        ridge_score: best_frac,
        arrow_pixels: best_area,
        screen_w: w,
        screen_h: h,
        reason: None,
    }
}
