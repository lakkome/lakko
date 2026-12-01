// SPDX-License-Identifier: AGPL-3.0-or-later
// SPDX-FileCopyrightText: 2026 Lakko Contributors

//! What the compositors draw, decided once for every client: the two blur
//! strengths, how a picture (a preset or an own photo) fills the frame, and
//! where a camera frame sits in the model input. The pictures themselves are
//! files each client bundles or stores (UX `call-backgrounds.md` sections 2.3
//! and 5).

/// The two blur choices.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BlurStrength {
    /// `Blur`: keeps the room's colours, hides its details.
    Light,
    /// `Strong blur`: nothing in the room can be told apart.
    Strong,
}

/// How a compositor blurs the frame: scale it down by `divisor` in each
/// direction, run a separable Gaussian of `sigma` (in pixels of the scaled
/// frame) with `radius` taps on each side, and scale back up when blending.
/// Blurring at a quarter size keeps the strong blur affordable on a phone's
/// GPU.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BlurParameters {
    /// Down-scale factor, in each direction.
    pub divisor: u32,
    /// Gaussian standard deviation, in pixels of the scaled frame.
    pub sigma: f32,
    /// Taps on each side of the centre (`ceil(3 * sigma)`, at least 1).
    pub radius: u32,
}

/// Blur standard deviation as a share of the frame height, before
/// down-scaling. Chosen, not measured: about 9 px and 26 px on a 720p frame.
const LIGHT_SIGMA_PER_HEIGHT: f32 = 0.012;
const STRONG_SIGMA_PER_HEIGHT: f32 = 0.036;
const BLUR_DIVISOR: u32 = 4;
const MAX_FRAME_SIDE: u32 = 4096;

/// The blur for `strength` on a frame `frame_height` pixels tall.
#[must_use]
pub fn blur_parameters(strength: BlurStrength, frame_height: u32) -> BlurParameters {
    let per_height = match strength {
        BlurStrength::Light => LIGHT_SIGMA_PER_HEIGHT,
        BlurStrength::Strong => STRONG_SIGMA_PER_HEIGHT,
    };
    #[allow(clippy::cast_precision_loss)]
    let height = frame_height.clamp(1, MAX_FRAME_SIDE) as f32;
    #[allow(clippy::cast_precision_loss)]
    let sigma = (height * per_height / BLUR_DIVISOR as f32).max(0.5);
    // sigma <= 4096 * 0.036 / 4 < 37, so 3 * sigma fits a u32 easily.
    #[allow(clippy::cast_possible_truncation, clippy::cast_sign_loss)]
    let radius = ((3.0 * sigma).ceil() as u32).max(1);
    BlurParameters {
        divisor: BLUR_DIVISOR,
        sigma,
        radius,
    }
}

/// A rectangle of a source picture, in its pixels.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SourceRect {
    /// Left edge.
    pub x: f32,
    /// Top edge.
    pub y: f32,
    /// Width.
    pub width: f32,
    /// Height.
    pub height: f32,
}

/// The part of a `src_width` x `src_height` picture that fills a
/// `dst_width` x `dst_height` frame edge to edge: the largest centred
/// rectangle of the frame's shape (UX section 2.3: cropped from the centre).
/// Zero sizes read as 1.
#[must_use]
pub fn cover_source_rect(
    src_width: u32,
    src_height: u32,
    dst_width: u32,
    dst_height: u32,
) -> SourceRect {
    #[allow(clippy::cast_precision_loss)]
    let [sw, sh, dw, dh] = [src_width, src_height, dst_width, dst_height].map(|v| v.max(1) as f32);
    let (width, height) = if sw * dh > dw * sh {
        // The source is wider than the frame: keep its height.
        (sh * dw / dh, sh)
    } else {
        (sw, sw * dh / dw)
    };
    SourceRect {
        x: (sw - width) / 2.0,
        y: (sh - height) / 2.0,
        width,
        height,
    }
}

/// Where a whole `frame_width` x `frame_height` camera frame (upright, as the
/// person sees it) is drawn inside the model's input picture: as large as fits,
/// shape kept, centred, the rest left black. A frame of another shape is never
/// stretched (the model was trained on undistorted pictures), so a phone held
/// upright gets bars at the sides. The mask is read back through the same
/// rectangle. In pixels of the model input ([`crate::INPUT_WIDTH`] x
/// [`crate::INPUT_HEIGHT`]). Zero sizes read as 1.
#[must_use]
pub fn model_input_rect(frame_width: u32, frame_height: u32) -> SourceRect {
    #[allow(clippy::cast_precision_loss)]
    let [fw, fh] = [frame_width, frame_height].map(|v| v.max(1) as f32);
    #[allow(clippy::cast_precision_loss)]
    let [mw, mh] = [crate::INPUT_WIDTH as f32, crate::INPUT_HEIGHT as f32];
    let scale = (mw / fw).min(mh / fh);
    let (width, height) = (fw * scale, fh * scale);
    SourceRect {
        x: (mw - width) / 2.0,
        y: (mh - height) / 2.0,
        width,
        height,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    #[test]
    fn blur_at_720p() {
        let light = blur_parameters(BlurStrength::Light, 720);
        let strong = blur_parameters(BlurStrength::Strong, 720);
        assert_eq!(light.divisor, 4);
        assert!((light.sigma - 2.16).abs() < 1e-3);
        assert_eq!(light.radius, 7);
        assert!((strong.sigma - 6.48).abs() < 1e-3);
        assert_eq!(strong.radius, 20);
        assert!(blur_parameters(BlurStrength::Light, 0).radius >= 1);
    }

    #[test]
    fn cover_crops_the_centre() {
        // 4:3 photo into a 16:9 frame: full width, centre band.
        let r = cover_source_rect(1600, 1200, 1280, 720);
        assert_eq!((r.x, r.width), (0.0, 1600.0));
        assert!((r.height - 900.0).abs() < 1e-3);
        assert!((r.y - 150.0).abs() < 1e-3);
        // Panorama into 16:9: full height, centre slice.
        let r = cover_source_rect(4000, 1000, 1280, 720);
        assert_eq!((r.y, r.height), (0.0, 1000.0));
        assert!((r.width - 1777.778).abs() < 1e-2);
    }

    #[test]
    fn model_input_keeps_the_frame_shape() {
        let wide = model_input_rect(1280, 720);
        assert_eq!(
            (wide.x, wide.y, wide.width, wide.height),
            (0.0, 0.0, 256.0, 144.0)
        );
        let upright = model_input_rect(720, 1280);
        assert!((upright.height - 144.0).abs() < 1e-3);
        assert!((upright.width - 81.0).abs() < 1e-3);
        assert!((upright.x - 87.5).abs() < 1e-3);
        let square = model_input_rect(640, 640);
        assert!((square.width - 144.0).abs() < 1e-3 && (square.x - 56.0).abs() < 1e-3);
    }

    proptest! {
        #[test]
        fn cover_stays_inside_and_keeps_the_frame_shape(
            sw in 1u32..5000, sh in 1u32..5000, dw in 1u32..5000, dh in 1u32..5000
        ) {
            let r = cover_source_rect(sw, sh, dw, dh);
            #[allow(clippy::cast_precision_loss)]
            let (sw, sh, dw, dh) = (sw as f32, sh as f32, dw as f32, dh as f32);
            prop_assert!(r.x >= -1e-3 && r.y >= -1e-3);
            prop_assert!(r.x + r.width <= sw * (1.0 + 1e-5) + 1e-3);
            prop_assert!(r.y + r.height <= sh * (1.0 + 1e-5) + 1e-3);
            prop_assert!((r.width / r.height - dw / dh).abs() <= 1e-3 * (dw / dh).max(1.0));
        }
    }
}
