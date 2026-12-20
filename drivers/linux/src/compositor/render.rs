use std::slice;

use anyhow::{Result, anyhow, bail};
use jpeg_encoder::ColorType;
use smithay::{
    backend::{
        allocator::Fourcc,
        renderer::{
            Bind, Offscreen, damage::OutputDamageTracker,
            element::surface::WaylandSurfaceRenderElement,
            pixman::PixmanRenderer,
        },
    },
    desktop::{Space, Window, space::render_output},
    output::Output,
    reexports::pixman,
    utils::Size,
};

use super::preview::PreviewWindow;
use crate::screenshot::{ScreenshotBlob, encode_jpeg_with_cap, frame_hash};

/// Encapsulated Pixman offscreen renderer shared by JPEG screenshot capture and
/// the optional host Wayland preview window:
/// - `visual_seq` fast-path (skips rendering when no surface committed)
/// - persistent offscreen `pixman::Image` with incremental damage (`age = 1`)
/// - zero-copy pixel readback directly from Pixman memory
/// - `render_gen` + content-hash deduplication so preview + screenshot never
///   double-render the same frame
pub(crate) struct PixmanCapture {
    renderer: PixmanRenderer,
    damage_tracker: OutputDamageTracker,
    offscreen: Option<pixman::Image<'static, 'static>>,
    packed_scratch: Vec<u8>,
    width: u32,
    height: u32,
    quality: u8,
    enabled: bool,
    last_render_seq: Option<u64>,
    render_gen: u64,
    last_encoded_seq: Option<u64>,
    last_encoded_gen: u64,
    last_hash: Option<u64>,
    last_blob: Option<ScreenshotBlob>,
    last_jpeg_cap: usize,
}

#[derive(Clone, Debug)]
pub(crate) struct CaptureResult {
    pub(crate) blob: Option<ScreenshotBlob>,
    pub(crate) cached: bool,
}

impl PixmanCapture {
    pub(crate) fn new(
        output: &Output,
        width: u32,
        height: u32,
        enabled: bool,
        quality: u8,
    ) -> Result<Self> {
        let renderer = PixmanRenderer::new()
            .map_err(|e| anyhow!("PixmanRenderer::new failed: {e}"))?;
        let damage_tracker = OutputDamageTracker::from_output(output);
        Ok(Self {
            renderer,
            damage_tracker,
            offscreen: None,
            packed_scratch: Vec::new(),
            width,
            height,
            quality,
            enabled,
            last_render_seq: None,
            render_gen: 0,
            last_encoded_seq: None,
            last_encoded_gen: 0,
            last_hash: None,
            last_blob: None,
            last_jpeg_cap: 32 * 1024,
        })
    }

    fn ensure_rendered(
        &mut self,
        output: &Output,
        space: &Space<Window>,
        visual_seq: u64,
    ) -> Result<()> {
        if self.last_render_seq == Some(visual_seq) && self.offscreen.is_some()
        {
            return Ok(());
        }
        let size: Size<i32, _> = (self.width as i32, self.height as i32).into();
        let fresh = self.offscreen.is_none();
        if fresh {
            let img = self
                .renderer
                .create_buffer(Fourcc::Abgr8888, size)
                .map_err(|e| anyhow!("pixman create_buffer: {e}"))?;
            self.offscreen = Some(img);
        }
        let img = self.offscreen.as_mut().unwrap();
        // Reuse the persistent offscreen buffer so OutputDamageTracker only
        // re-composites damaged rectangles (age = 1 after first frame).
        let age = if fresh { 0 } else { 1 };
        let damaged = {
            let mut fb = self
                .renderer
                .bind(img)
                .map_err(|e| anyhow!("pixman bind: {e}"))?;
            let empty: [WaylandSurfaceRenderElement<PixmanRenderer>; 0] = [];
            let res = render_output(
                output,
                &mut self.renderer,
                &mut fb,
                1.0,
                age,
                [space],
                &empty,
                &mut self.damage_tracker,
                [0.12, 0.12, 0.12, 1.0],
            )
            .map_err(|e| anyhow!("pixman render_output: {e}"))?;
            res.damage.is_some()
        };
        self.last_render_seq = Some(visual_seq);
        if fresh || damaged {
            self.render_gen = self.render_gen.wrapping_add(1);
        }
        Ok(())
    }

    fn read_packed_rgba(&mut self) -> Result<&[u8]> {
        let img = self.offscreen.as_mut().unwrap();
        let stride = img.stride();
        let h = img.height();
        let row_bytes = (self.width as usize) * 4;
        if stride < row_bytes || h < self.height as usize {
            bail!(
                "unexpected pixman image dims: {}x{} stride={stride}",
                img.width(),
                h
            );
        }
        // SAFETY: no active renderer bind exists, `img` is exclusively borrowed,
        // and `img.data()` points to `stride * h` valid bytes for `img`'s lifetime.
        let raw = unsafe {
            slice::from_raw_parts(img.data() as *const u8, stride * h)
        };
        if stride == row_bytes {
            Ok(&raw[..row_bytes * self.height as usize])
        } else {
            self.packed_scratch.clear();
            self.packed_scratch
                .reserve(row_bytes * self.height as usize);
            for r in 0..self.height as usize {
                self.packed_scratch.extend_from_slice(
                    &raw[r * stride..r * stride + row_bytes],
                );
            }
            Ok(&self.packed_scratch)
        }
    }

    pub(crate) fn present_preview(
        &mut self,
        output: &Output,
        space: &Space<Window>,
        visual_seq: u64,
        preview: &mut PreviewWindow,
    ) -> Result<()> {
        if !preview.needs_present(visual_seq) {
            return Ok(());
        }
        self.ensure_rendered(output, space, visual_seq)?;
        let pixels = self.read_packed_rgba()?;
        let _ = preview.present_rgba(pixels, visual_seq)?;
        Ok(())
    }

    pub(crate) fn capture(
        &mut self,
        output: &Output,
        space: &Space<Window>,
        visual_seq: u64,
    ) -> Result<CaptureResult> {
        if !self.enabled {
            return Ok(CaptureResult {
                blob: None,
                cached: false,
            });
        }
        // Fast path: nothing committed since last capture -> zero render/encode cost.
        if self.last_encoded_seq == Some(visual_seq)
            && let Some(blob) = &self.last_blob
        {
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
        }

        self.ensure_rendered(output, space, visual_seq)?;

        if self.last_encoded_gen == self.render_gen
            && let Some(blob) = &self.last_blob
        {
            self.last_encoded_seq = Some(visual_seq);
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
        }

        let (w, h, quality, cap) =
            (self.width, self.height, self.quality, self.last_jpeg_cap);
        let hash = {
            let pixels = self.read_packed_rgba()?;
            frame_hash(pixels, w, h)
        };
        self.last_encoded_seq = Some(visual_seq);
        self.last_encoded_gen = self.render_gen;
        if self.last_hash == Some(hash)
            && let Some(blob) = &self.last_blob
        {
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
        }

        let blob = {
            let pixels = self.read_packed_rgba()?;
            encode_jpeg_with_cap(pixels, w, h, ColorType::Rgba, quality, cap)?
        };
        self.last_jpeg_cap = self
            .last_jpeg_cap
            .max(blob.bytes.len().saturating_add(4096));
        self.last_hash = Some(hash);
        self.last_blob = Some(blob.clone());
        Ok(CaptureResult {
            blob: Some(blob),
            cached: false,
        })
    }
}
