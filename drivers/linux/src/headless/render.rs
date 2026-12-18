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

use crate::screenshot::{ScreenshotBlob, encode_jpeg_with_cap, frame_hash};

/// Encapsulated Pixman offscreen screenshot capture with:
/// - `visual_seq` fast-path (skips rendering & encoding when no surface committed)
/// - persistent offscreen `pixman::Image` with incremental damage (`age = 1`)
/// - zero-copy pixel readback directly from Pixman memory (no `copy_framebuffer` blit)
/// - content-hash deduplication
pub(crate) struct PixmanCapture {
    renderer: PixmanRenderer,
    damage_tracker: OutputDamageTracker,
    offscreen: Option<pixman::Image<'static, 'static>>,
    width: u32,
    height: u32,
    quality: u8,
    enabled: bool,
    last_seq: Option<u64>,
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
            width,
            height,
            quality,
            enabled,
            last_seq: None,
            last_hash: None,
            last_blob: None,
            last_jpeg_cap: 32 * 1024,
        })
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
        // Fast path: nothing committed since last render -> zero render/encode cost.
        if self.last_seq == Some(visual_seq)
            && let Some(blob) = &self.last_blob
        {
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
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

        if !fresh
            && !damaged
            && let Some(blob) = &self.last_blob
        {
            self.last_seq = Some(visual_seq);
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
        }

        // Zero-copy readback directly from Pixman's CPU-backed image memory.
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
        // SAFETY: `fb` is dropped above, `img` is exclusively borrowed, and
        // `img.data()` points to `stride * h` valid bytes for `img`'s lifetime.
        let raw = unsafe {
            slice::from_raw_parts(img.data() as *const u8, stride * h)
        };
        let mut packed = Vec::new();
        let pixels = if stride == row_bytes {
            &raw[..row_bytes * self.height as usize]
        } else {
            packed.reserve(row_bytes * self.height as usize);
            for r in 0..self.height as usize {
                packed.extend_from_slice(
                    &raw[r * stride..r * stride + row_bytes],
                );
            }
            &packed
        };

        let hash = frame_hash(pixels, self.width, self.height);
        self.last_seq = Some(visual_seq);
        if self.last_hash == Some(hash)
            && let Some(blob) = &self.last_blob
        {
            return Ok(CaptureResult {
                blob: Some(blob.clone()),
                cached: true,
            });
        }

        let blob = encode_jpeg_with_cap(
            pixels,
            self.width,
            self.height,
            ColorType::Rgba,
            self.quality,
            self.last_jpeg_cap,
        )?;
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
