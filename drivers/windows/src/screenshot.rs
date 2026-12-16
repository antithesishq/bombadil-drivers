//! Damage-driven desktop screencast (DXGI Desktop Duplication, with GDI
//! fallback) and JPEG/PNG window encoding.
//!
//! Follows `bombadil-browser` and `bombadil-linux`: a fast DXGI acquire thread
//! watches compositor presents (filtered by dirty rects intersecting the app's
//! windows). The observer selects a raw frame before encoding it.

use std::collections::BTreeMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

fn lock_or_recover<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

use anyhow::{Context, Result, ensure};
use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
use windows::Win32::Foundation::{HWND, RECT};
use windows::Win32::Graphics::Direct3D::D3D_DRIVER_TYPE_HARDWARE;
use windows::Win32::Graphics::Direct3D11::{
    D3D11_BOX, D3D11_CPU_ACCESS_READ, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
    D3D11_MAP_READ, D3D11_MAPPED_SUBRESOURCE, D3D11_SDK_VERSION,
    D3D11_TEXTURE2D_DESC, D3D11_USAGE_STAGING, D3D11CreateDevice, ID3D11Device,
    ID3D11DeviceContext, ID3D11Texture2D,
};
use windows::Win32::Graphics::Dxgi::Common::{
    DXGI_FORMAT_B8G8R8A8_UNORM, DXGI_SAMPLE_DESC,
};
use windows::Win32::Graphics::Dxgi::{
    DXGI_ERROR_ACCESS_LOST, DXGI_ERROR_WAIT_TIMEOUT, DXGI_OUTDUPL_FRAME_INFO,
    DXGI_OUTDUPL_MOVE_RECT, IDXGIDevice, IDXGIOutput1, IDXGIOutputDuplication,
};
use windows::Win32::Graphics::Gdi::{
    BI_RGB, BITMAPINFO, BITMAPINFOHEADER, BitBlt, CreateCompatibleBitmap,
    CreateCompatibleDC, DIB_RGB_COLORS, DeleteDC, DeleteObject, GetDC,
    GetDIBits, HBITMAP, HDC, ReleaseDC, SRCCOPY, SelectObject,
};
use windows::Win32::UI::WindowsAndMessaging::GetWindowRect;
use windows::core::Interface;

use crate::protocol::ScreenshotBlob;
use crate::regions::{Change, Rect, inset};

pub const DEFAULT_JPEG_QUALITY: u8 = 50;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ScreenshotFormat {
    Jpeg,
    Png,
}

impl ScreenshotFormat {
    pub fn media_type(self) -> &'static str {
        match self {
            Self::Jpeg => "image/jpeg",
            Self::Png => "image/png",
        }
    }
}

#[derive(Clone, Copy, Default)]
pub struct ShotProfile {
    pub mode: &'static str,
    pub copy_us: u128,
    pub capture_us: u128,
    pub encode_us: u128,
    pub width: i32,
    pub height: i32,
}

#[derive(Default)]
struct SharedState {
    visual_seq: u64,
    crop: Option<[i32; 4]>,
    watch_rects: Vec<[i32; 4]>,
    latest: Option<Arc<RawFrame>>,
    dxgi_active: bool,
}

pub(crate) struct RawFrame {
    seq: u64,
    crop: [i32; 4],
    w: u32,
    h: u32,
    copy_us: u128,
    bgra: Vec<u8>,
    origin: [i32; 2],
    acquired: Instant,
}

impl RawFrame {
    fn blank(&self, rect: Rect) -> bool {
        let [l, t, r, b] = inset(rect, self.origin, self.w, self.h);
        if l == r || t == b {
            return false;
        }
        let stride = self.w as usize;
        let first = (t * stride + l) * 4;
        let color = &self.bgra[first..first + 4];
        (t..b).all(|y| {
            self.bgra[(y * stride + l) * 4..(y * stride + r) * 4]
                .chunks_exact(4)
                .all(|px| px == color)
        })
    }

    fn differs(&self, old: &Self, rect: Rect, opening: bool) -> bool {
        if (self.origin, self.w, self.h) != (old.origin, old.w, old.h) {
            return true;
        }
        let [l, t, r, b] = inset(rect, self.origin, self.w, self.h);
        if l == r || t == b {
            return false;
        }
        // A caret or pane divider behind a new dialog can change a narrow
        // strip. Require at least 1/8 of samples to change, at any opacity.
        if opening && (r - l) * (b - t) >= 4096 {
            let mut changed = 0;
            let mut samples = 0;
            for row in (t..b).step_by(((b - t) / 32).max(1)) {
                for col in (l..r).step_by(((r - l) / 32).max(1)) {
                    let i = (row * self.w as usize + col) * 4;
                    samples += 1;
                    if self.bgra[i..i + 3] != old.bgra[i..i + 3] {
                        changed += 1;
                    }
                }
            }
            return changed * 8 >= samples;
        }
        (t..b).any(|row| {
            let base = row * self.w as usize;
            let range = (base + l) * 4..(base + r) * 4;
            self.bgra[range.clone()] != old.bgra[range]
        })
    }
}

#[derive(Default)]
struct RegionWait {
    last: Option<Arc<RawFrame>>,
    quiet_at: Option<Instant>,
    painted: bool,
}

impl RegionWait {
    fn ready_at(
        &mut self,
        frame: &Arc<RawFrame>,
        previous: Option<&RawFrame>,
        changes: &BTreeMap<[i32; 4], Change>,
    ) -> Option<Instant> {
        let Some(previous) = previous else {
            return Some(frame.acquired);
        };
        if changes.is_empty() {
            return Some(frame.acquired);
        }
        if self
            .last
            .as_ref()
            .is_none_or(|last| !Arc::ptr_eq(last, frame))
        {
            let mut any = false;
            let mut pending = false;
            for (&rect, &kind) in changes {
                if std::ptr::eq(frame.as_ref(), previous)
                    || !frame.differs(
                        previous,
                        rect,
                        kind == Change::DialogOpened,
                    )
                {
                    // Hover-only buttons can occupy solid background in both
                    // trees. They cannot confirm a repaint on their own.
                    if !matches!(
                        kind,
                        Change::ButtonAppeared | Change::ButtonDisappeared
                    ) || !frame.blank(rect)
                    {
                        pending = true;
                    }
                    continue;
                }
                any = true;
                let ms = match kind {
                    Change::Disappeared | Change::ButtonDisappeared => 34,
                    // A missed present during a fade can leave a gap >24 ms.
                    Change::DialogOpened => 30,
                    Change::Appeared | Change::ButtonAppeared => 17,
                    Change::Changed => continue,
                };
                if self
                    .last
                    .as_ref()
                    .is_none_or(|last| frame.differs(last, rect, false))
                {
                    self.quiet_at = self
                        .quiet_at
                        .max(Some(frame.acquired + Duration::from_millis(ms)));
                }
            }
            self.last = Some(frame.clone());
            self.painted = any && !pending;
        }
        self.painted
            .then_some(self.quiet_at.unwrap_or(frame.acquired))
    }
}

/// Background DXGI Desktop Duplication watcher with a
/// reusable-DC GDI fallback for environments where DXGI output duplication is
/// unavailable or the window resized after the last DXGI frame.
pub struct DesktopScreencast {
    shared: Arc<(Mutex<SharedState>, Condvar)>,
    stop: Arc<AtomicBool>,
    acquire_worker: Option<JoinHandle<()>>,
    encoded: Option<(u64, ScreenshotBlob, i32, i32)>,
    scaled: Vec<u8>,
    format: ScreenshotFormat,
    quality: u8,
    gdi: GdiCapture,
    pub(crate) last_capture: Option<Arc<RawFrame>>,
    min_seq: u64,
}

impl DesktopScreencast {
    /// Starts the DXGI background watcher. When `encode` is `false`, the
    /// watcher still tracks `visual_seq` on DWM presents for frame-driven
    /// settling without copying or encoding pixels.
    pub fn start(
        encode: bool,
        format: ScreenshotFormat,
        quality: u8,
        on_present: Option<Arc<dyn Fn() + Send + Sync>>,
    ) -> Self {
        let quality = quality.clamp(1, 100);
        let shared =
            Arc::new((Mutex::new(SharedState::default()), Condvar::new()));
        let stop = Arc::new(AtomicBool::new(false));

        let acquire_worker = match DxgiDuplicator::new() {
            Ok(mut dup) => {
                lock_or_recover(&shared.0).dxgi_active = true;
                let sh = shared.clone();
                let st = stop.clone();
                Some(thread::spawn(move || {
                    dxgi_loop(
                        &mut dup,
                        encode,
                        &sh,
                        &st,
                        on_present.as_deref(),
                    );
                }))
            }
            Err(err) => {
                eprintln!(
                    "bombadil-windows: DXGI duplication unavailable ({err:#}); using GDI"
                );
                None
            }
        };

        Self {
            shared,
            stop,
            acquire_worker,
            encoded: None,
            scaled: Vec::new(),
            format,
            quality,
            gdi: GdiCapture::default(),
            last_capture: None,
            min_seq: 0,
        }
    }

    pub fn has_damage_watch(&self) -> bool {
        lock_or_recover(&self.shared.0).dxgi_active
    }

    pub fn set_crop(&self, rect: Option<[i32; 4]>) {
        lock_or_recover(&self.shared.0).crop = rect;
    }

    /// Updates the set of visible app window rects (`[x, y, w, h]`) used to
    /// filter DXGI dirty rects so unrelated desktop repaints don't spuriously
    /// wake post-action settling.
    pub fn set_watch_rects(&self, rects: Vec<[i32; 4]>) {
        lock_or_recover(&self.shared.0).watch_rects = rects;
    }

    /// Returns the screenshot and whether its freshness is uncertain.
    pub(crate) fn capture_window(
        &mut self,
        hwnd: HWND,
        previous: Option<&RawFrame>,
        changes: &BTreeMap<[i32; 4], Change>,
        deadline: Instant,
        prof: &mut ShotProfile,
    ) -> Result<(ScreenshotBlob, bool)> {
        let mut rect = RECT::default();
        unsafe { GetWindowRect(hwnd, &mut rect) }?;
        let crop = [
            rect.left,
            rect.top,
            rect.right - rect.left,
            rect.bottom - rect.top,
        ];
        ensure!(crop[2] > 0 && crop[3] > 0, "the window has no area");
        self.set_crop(Some(crop));

        let mut wait = RegionWait::default();
        let start = Instant::now();
        let mut g = lock_or_recover(&self.shared.0);
        // A preceding tab switch or an underlying dialog's fade can already
        // have changed the new dialog's rectangle before UIA reported it.
        let opening = changes.values().any(|&c| c == Change::DialogOpened);
        let limit =
            deadline + Duration::from_millis(if opening { 100 } else { 34 });
        let target = self
            .min_seq
            .max(g.visual_seq + u64::from(previous.is_none() || opening));
        while g.dxgi_active {
            let now = Instant::now();
            let mut wake = deadline;
            if let Some(raw) = &g.latest
                && raw.crop == crop
                && raw.seq >= target
            {
                let quiet_at = wait.ready_at(raw, previous, changes);
                // Only a region still painting earns extra time. A missing
                // repaint or an unrelated present cannot prolong the wait.
                // Allow an in-flight copy to reach the observer as well.
                let pending_deadline = quiet_at
                    .filter(|_| wait.quiet_at.is_some())
                    .map_or(deadline, |t| {
                        deadline.max((t + Duration::from_millis(10)).min(limit))
                    });
                let stable = quiet_at
                    .is_some_and(|t| t <= now && t <= pending_deadline)
                    && (changes.is_empty() || raw.seq == g.visual_seq);
                if stable || now >= pending_deadline {
                    let raw = raw.clone();
                    drop(g);
                    self.last_capture = Some(raw.clone());
                    let enc = Instant::now();
                    if self.encoded.as_ref().is_none_or(|e| e.0 != raw.seq) {
                        let (bytes, w, h) = encode_bgra(
                            &raw.bgra,
                            raw.w,
                            raw.h,
                            self.format,
                            self.quality,
                            &mut self.scaled,
                        )?;
                        let blob = ScreenshotBlob {
                            media_type: self.format.media_type(),
                            bytes: Arc::new(bytes),
                        };
                        self.encoded =
                            Some((raw.seq, blob, w as i32, h as i32));
                    }
                    let (_, blob, width, height) =
                        self.encoded.as_ref().unwrap();
                    *prof = ShotProfile {
                        mode: if stable {
                            "dxgi_cached"
                        } else {
                            "dxgi_unconfirmed"
                        },
                        capture_us: start.elapsed().as_micros(),
                        encode_us: enc.elapsed().as_micros(),
                        copy_us: raw.copy_us,
                        width: *width,
                        height: *height,
                    };
                    return Ok((blob.clone(), !stable));
                }
                wake = quiet_at
                    .filter(|&t| t > now)
                    .map_or(pending_deadline, |t| pending_deadline.min(t));
            }
            if now >= wake {
                break;
            }
            g = self
                .shared
                .1
                .wait_timeout(g, wake - now)
                .unwrap_or_else(|e| e.into_inner())
                .0;
        }
        // Never go back to a cached DXGI frame that predates this live copy.
        self.min_seq = g.visual_seq + 1;
        drop(g);
        let waited = start.elapsed().as_micros();
        let blob = self.gdi.capture(crop, self.format, self.quality, prof)?;
        prof.capture_us += waited;
        self.last_capture = Some(Arc::new(RawFrame {
            seq: 0,
            crop,
            w: crop[2] as u32,
            h: crop[3] as u32,
            origin: [crop[0], crop[1]],
            acquired: Instant::now(),
            bgra: std::mem::take(&mut self.gdi.bgra),
            copy_us: prof.copy_us,
        }));
        Ok((blob, true))
    }
}

impl Drop for DesktopScreencast {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        self.shared.1.notify_all();
        if let Some(h) = self.acquire_worker.take() {
            let _ = h.join();
        }
    }
}

struct DxgiDuplicator {
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    duplication: IDXGIOutputDuplication,
    desktop_rect: RECT,
    staging: Option<(ID3D11Texture2D, u32, u32)>,
    bgra: Vec<u8>,
    dirty_buf: Vec<RECT>,
    move_buf: Vec<DXGI_OUTDUPL_MOVE_RECT>,
}

impl DxgiDuplicator {
    fn new() -> Result<Self> {
        unsafe {
            let mut device = None;
            let mut context = None;
            D3D11CreateDevice(
                None,
                D3D_DRIVER_TYPE_HARDWARE,
                windows::Win32::Foundation::HMODULE::default(),
                D3D11_CREATE_DEVICE_BGRA_SUPPORT,
                None,
                D3D11_SDK_VERSION,
                Some(&mut device),
                None,
                Some(&mut context),
            )
            .context("D3D11CreateDevice")?;
            let device = device.context("no D3D11 device")?;
            let context = context.context("no D3D11 context")?;
            let (duplication, desktop_rect) = create_duplication(&device)?;
            Ok(Self {
                device,
                context,
                duplication,
                desktop_rect,
                staging: None,
                bgra: Vec::new(),
                dirty_buf: Vec::new(),
                move_buf: Vec::new(),
            })
        }
    }

    fn recreate(&mut self) -> Result<()> {
        let (dup, rect) = unsafe { create_duplication(&self.device)? };
        self.duplication = dup;
        self.desktop_rect = rect;
        Ok(())
    }

    /// Returns `true` if the acquired frame's dirty or move rects intersect any
    /// watched app window rect (or conservatively `true` when metadata is
    /// unavailable or no watch rects are set yet).
    fn frame_touches_windows(
        &mut self,
        info: &DXGI_OUTDUPL_FRAME_INFO,
        watch_rects: &[[i32; 4]],
    ) -> bool {
        if watch_rects.is_empty() || info.TotalMetadataBufferSize == 0 {
            return true;
        }
        let dr = self.desktop_rect;
        let max_dirty =
            (info.TotalMetadataBufferSize as usize / size_of::<RECT>()).max(1);
        if self.dirty_buf.len() < max_dirty {
            self.dirty_buf.resize(max_dirty, RECT::default());
        }
        let mut dirty_bytes = 0u32;
        let dirty_ok = unsafe {
            self.duplication.GetFrameDirtyRects(
                (self.dirty_buf.len() * size_of::<RECT>()) as u32,
                self.dirty_buf.as_mut_ptr(),
                &mut dirty_bytes,
            )
        }
        .is_ok();
        if !dirty_ok {
            return true;
        }
        let dirty_count = dirty_bytes as usize / size_of::<RECT>();
        for r in &self.dirty_buf[..dirty_count] {
            if rect_hits_any(r, dr, watch_rects) {
                return true;
            }
        }

        let max_move = (info.TotalMetadataBufferSize as usize
            / size_of::<DXGI_OUTDUPL_MOVE_RECT>())
        .max(1);
        if self.move_buf.len() < max_move {
            self.move_buf
                .resize(max_move, DXGI_OUTDUPL_MOVE_RECT::default());
        }
        let mut move_bytes = 0u32;
        let move_ok = unsafe {
            self.duplication.GetFrameMoveRects(
                (self.move_buf.len() * size_of::<DXGI_OUTDUPL_MOVE_RECT>())
                    as u32,
                self.move_buf.as_mut_ptr(),
                &mut move_bytes,
            )
        }
        .is_ok();
        if !move_ok {
            return dirty_count == 0;
        }
        let move_count =
            move_bytes as usize / size_of::<DXGI_OUTDUPL_MOVE_RECT>();
        for m in &self.move_buf[..move_count] {
            if rect_hits_any(&m.DestinationRect, dr, watch_rects) {
                return true;
            }
        }

        // If the driver reported neither dirty nor move rects despite a
        // non-zero metadata size, treat conservatively as touching.
        dirty_count == 0 && move_count == 0
    }

    fn copy_crop(
        &mut self,
        desktop_tex: &ID3D11Texture2D,
        crop: [i32; 4],
    ) -> Result<Option<(u32, u32)>> {
        let dr = self.desktop_rect;
        let x0 = crop[0].max(dr.left);
        let y0 = crop[1].max(dr.top);
        let x1 = (crop[0] + crop[2]).min(dr.right);
        let y1 = (crop[1] + crop[3]).min(dr.bottom);
        // Crop to the visible intersection on this output so maximized windows
        // (whose DWM border extends to negative coordinates) still use DXGI.
        if x1 <= x0 || y1 <= y0 {
            return Ok(None);
        }
        let w = (x1 - x0) as u32;
        let h = (y1 - y0) as u32;
        let need_new = self
            .staging
            .as_ref()
            .is_none_or(|(_, sw, sh)| *sw != w || *sh != h);
        if need_new {
            let desc = D3D11_TEXTURE2D_DESC {
                Width: w,
                Height: h,
                MipLevels: 1,
                ArraySize: 1,
                Format: DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleDesc: DXGI_SAMPLE_DESC {
                    Count: 1,
                    Quality: 0,
                },
                Usage: D3D11_USAGE_STAGING,
                BindFlags: 0,
                CPUAccessFlags: D3D11_CPU_ACCESS_READ.0 as u32,
                MiscFlags: 0,
            };
            let mut tex = None;
            unsafe {
                self.device
                    .CreateTexture2D(&desc, None, Some(&mut tex))
                    .context("CreateTexture2D staging")?;
            }
            self.staging = Some((tex.context("no staging texture")?, w, h));
        }
        let (staging, _, _) = self.staging.as_ref().unwrap();
        let src_box = D3D11_BOX {
            left: (x0 - dr.left) as u32,
            top: (y0 - dr.top) as u32,
            front: 0,
            right: (x1 - dr.left) as u32,
            bottom: (y1 - dr.top) as u32,
            back: 1,
        };
        unsafe {
            self.context.CopySubresourceRegion(
                staging,
                0,
                0,
                0,
                0,
                desktop_tex,
                0,
                Some(&src_box),
            );
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            self.context
                .Map(staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped))
                .context("Map staging")?;
            let row_bytes = (w * 4) as usize;
            let total = row_bytes * h as usize;
            self.bgra.resize(total, 0);
            let stride = mapped.RowPitch as usize;
            let src_ptr = mapped.pData as *const u8;
            if stride == row_bytes {
                std::ptr::copy_nonoverlapping(
                    src_ptr,
                    self.bgra.as_mut_ptr(),
                    total,
                );
            } else {
                for row in 0..h as usize {
                    std::ptr::copy_nonoverlapping(
                        src_ptr.add(row * stride),
                        self.bgra.as_mut_ptr().add(row * row_bytes),
                        row_bytes,
                    );
                }
            }
            self.context.Unmap(staging, 0);
        }
        Ok(Some((w, h)))
    }
}

unsafe fn create_duplication(
    device: &ID3D11Device,
) -> Result<(IDXGIOutputDuplication, RECT)> {
    let dxgi_device: IDXGIDevice = device.cast()?;
    let adapter = unsafe { dxgi_device.GetAdapter()? };
    let output = unsafe { adapter.EnumOutputs(0)? };
    let desc = unsafe { output.GetDesc()? };
    let output1: IDXGIOutput1 = output.cast()?;
    let duplication = unsafe { output1.DuplicateOutput(device)? };
    Ok((duplication, desc.DesktopCoordinates))
}

fn rect_hits_any(
    r: &RECT,
    desktop_rect: RECT,
    watch_rects: &[[i32; 4]],
) -> bool {
    if r.right <= r.left || r.bottom <= r.top {
        return false;
    }
    let rx0 = r.left + desktop_rect.left;
    let ry0 = r.top + desktop_rect.top;
    let rx1 = r.right + desktop_rect.left;
    let ry1 = r.bottom + desktop_rect.top;
    watch_rects.iter().any(|&[wx, wy, ww, wh]| {
        ww > 0
            && wh > 0
            && rx0 < wx + ww
            && rx1 > wx
            && ry0 < wy + wh
            && ry1 > wy
    })
}

fn dxgi_loop(
    dup: &mut DxgiDuplicator,
    encode: bool,
    shared: &Arc<(Mutex<SharedState>, Condvar)>,
    stop: &Arc<AtomicBool>,
    on_present: Option<&(dyn Fn() + Send + Sync)>,
) {
    let mut consecutive_errs = 0u8;
    let mut watch_rects_scratch: Vec<[i32; 4]> = Vec::new();
    let mut retired = None;
    while !stop.load(Ordering::Acquire) {
        let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
        let mut resource = None;
        let res = unsafe {
            dup.duplication
                .AcquireNextFrame(50, &mut info, &mut resource)
        };
        match res {
            Ok(()) => {
                let acquired = Instant::now();
                consecutive_errs = 0;
                // LastPresentTime == 0 means only mouse pointer shape/position
                // moved — not a real compositor frame change.
                let presented = info.LastPresentTime != 0;
                let (seq, crop) = if presented {
                    let crop = {
                        let g = lock_or_recover(&shared.0);
                        watch_rects_scratch.clear();
                        watch_rects_scratch.extend_from_slice(&g.watch_rects);
                        g.crop
                    };
                    if dup.frame_touches_windows(&info, &watch_rects_scratch) {
                        let mut g = lock_or_recover(&shared.0);
                        g.visual_seq = g.visual_seq.wrapping_add(1);
                        let seq = g.visual_seq;
                        // Wake waiters immediately before any GPU->CPU copy.
                        shared.1.notify_all();
                        drop(g);
                        if let Some(cb) = on_present {
                            cb();
                        }
                        (seq, crop)
                    } else {
                        (0, None)
                    }
                } else {
                    (0, None)
                };

                if seq != 0 && encode {
                    let copied = if let Some(crop) = crop
                        && let Some(res) = resource
                        && let Ok(tex) = res.cast::<ID3D11Texture2D>()
                    {
                        let cap_t = Instant::now();
                        let res = dup.copy_crop(&tex, crop);
                        let copy_us = cap_t.elapsed().as_micros();
                        let _ = unsafe { dup.duplication.ReleaseFrame() };
                        res.ok().flatten().map(|(w, h)| (crop, w, h, copy_us))
                    } else {
                        let _ = unsafe { dup.duplication.ReleaseFrame() };
                        None
                    };

                    if let Some((crop, w, h, copy_us)) = copied {
                        let mut g = lock_or_recover(&shared.0);
                        let old = g.latest.replace(Arc::new(RawFrame {
                            seq,
                            crop,
                            w,
                            h,
                            copy_us,
                            acquired,
                            origin: [
                                crop[0].max(dup.desktop_rect.left),
                                crop[1].max(dup.desktop_rect.top),
                            ],
                            bgra: std::mem::take(&mut dup.bgra),
                        }));
                        // The observer holds the last frame to compare local
                        // animation. Reclaim its buffer one present later.
                        if let Some(old) = std::mem::replace(&mut retired, old)
                            .and_then(Arc::into_inner)
                        {
                            dup.bgra = old.bgra;
                        }
                        shared.1.notify_all();
                    } else {
                        let mut g = lock_or_recover(&shared.0);
                        g.latest = None;
                        shared.1.notify_all();
                    }
                    continue;
                }
                let _ = unsafe { dup.duplication.ReleaseFrame() };
            }
            Err(e) if e.code() == DXGI_ERROR_WAIT_TIMEOUT => {
                consecutive_errs = 0;
            }
            Err(e) if e.code() == DXGI_ERROR_ACCESS_LOST => {
                if dup.recreate().is_err() {
                    consecutive_errs = consecutive_errs.saturating_add(1);
                    thread::sleep(Duration::from_millis(50));
                }
            }
            Err(_) => {
                consecutive_errs = consecutive_errs.saturating_add(1);
                if consecutive_errs >= 5 {
                    let mut g = lock_or_recover(&shared.0);
                    g.dxgi_active = false;
                    shared.1.notify_all();
                    break;
                }
                thread::sleep(Duration::from_millis(50));
            }
        }
    }
}

/// RAII guard for the desktop screen DC acquired via `GetDC(None)`.
struct ScreenDc(HDC);

impl Drop for ScreenDc {
    fn drop(&mut self) {
        unsafe {
            ReleaseDC(None, self.0);
        }
    }
}

/// Reusable-DC GDI capture with content-hash caching (fallback when DXGI
/// doesn't have a matching crop ready).
#[derive(Default)]
struct GdiCapture {
    memory_dc: Option<HDC>,
    bitmap: Option<(HBITMAP, i32, i32)>,
    bgra: Vec<u8>,
    scaled: Vec<u8>,
    last_hash: Option<u64>,
    last_blob: Option<ScreenshotBlob>,
    last_dim: (i32, i32),
}

impl GdiCapture {
    fn capture(
        &mut self,
        crop: [i32; 4],
        format: ScreenshotFormat,
        quality: u8,
        prof: &mut ShotProfile,
    ) -> Result<ScreenshotBlob> {
        let [x, y, width, height] = crop;
        let byte_len = usize::try_from(width)
            .ok()
            .and_then(|w| {
                usize::try_from(height)
                    .ok()
                    .and_then(|h| w.checked_mul(h)?.checked_mul(4))
            })
            .context("invalid screenshot dimensions")?;
        let cap_t = Instant::now();
        self.bgra.resize(byte_len, 0);
        unsafe {
            let raw_screen = GetDC(None);
            ensure!(!raw_screen.is_invalid(), "GetDC failed");
            let screen = ScreenDc(raw_screen);
            let memory = match self.memory_dc {
                Some(dc) => dc,
                None => {
                    let dc = CreateCompatibleDC(Some(screen.0));
                    ensure!(!dc.is_invalid(), "CreateCompatibleDC failed");
                    self.memory_dc = Some(dc);
                    dc
                }
            };
            let bitmap = match self.bitmap {
                Some((bmp, bw, bh)) if bw == width && bh == height => bmp,
                old => {
                    let bmp = CreateCompatibleBitmap(screen.0, width, height);
                    ensure!(!bmp.is_invalid(), "CreateCompatibleBitmap failed");
                    if let Some((old_bmp, _, _)) = old {
                        let _ = DeleteObject(old_bmp.into());
                    }
                    self.bitmap = Some((bmp, width, height));
                    bmp
                }
            };
            let previous = SelectObject(memory, bitmap.into());
            let copied = BitBlt(
                memory,
                0,
                0,
                width,
                height,
                Some(screen.0),
                x,
                y,
                SRCCOPY,
            );
            SelectObject(memory, previous);
            let mut info = BITMAPINFO {
                bmiHeader: BITMAPINFOHEADER {
                    biSize: size_of::<BITMAPINFOHEADER>() as u32,
                    biWidth: width,
                    biHeight: -height,
                    biPlanes: 1,
                    biBitCount: 32,
                    biCompression: BI_RGB.0,
                    ..Default::default()
                },
                ..Default::default()
            };
            let lines = GetDIBits(
                memory,
                bitmap,
                0,
                height as u32,
                Some(self.bgra.as_mut_ptr().cast()),
                &mut info,
                DIB_RGB_COLORS,
            );
            drop(screen);
            copied?;
            ensure!(lines == height, "failed to read the screen");
        }
        let capture_us = cap_t.elapsed().as_micros();

        let hash = frame_hash(&self.bgra, width as u32, height as u32);
        if self.last_hash == Some(hash)
            && let Some(blob) = &self.last_blob
        {
            *prof = ShotProfile {
                mode: "gdi_dedup",
                copy_us: capture_us,
                capture_us,
                encode_us: 0,
                width: self.last_dim.0,
                height: self.last_dim.1,
            };
            return Ok(blob.clone());
        }

        let enc_t = Instant::now();
        let (bytes, out_w, out_h) = encode_bgra(
            &self.bgra,
            width as u32,
            height as u32,
            format,
            quality,
            &mut self.scaled,
        )?;
        let encode_us = enc_t.elapsed().as_micros();
        let blob = ScreenshotBlob {
            media_type: format.media_type(),
            bytes: Arc::new(bytes),
        };
        self.last_hash = Some(hash);
        self.last_blob = Some(blob.clone());
        self.last_dim = (out_w as i32, out_h as i32);
        *prof = ShotProfile {
            mode: "gdi",
            copy_us: capture_us,
            capture_us,
            encode_us,
            width: out_w as i32,
            height: out_h as i32,
        };
        Ok(blob)
    }
}

impl Drop for GdiCapture {
    fn drop(&mut self) {
        unsafe {
            if let Some((bmp, _, _)) = self.bitmap.take() {
                let _ = DeleteObject(bmp.into());
            }
            if let Some(dc) = self.memory_dc.take() {
                let _ = DeleteDC(dc);
            }
        }
    }
}

/// Cap screenshots from HiDPI windows (> 1280 px on either axis) via a fast
/// 2x2 box-filter downscale, reducing 200% DPI captures to 1:1 logical pixels
/// and cutting JPEG encode CPU and trace blob size by ~4x.
const HIDPI_DOWNSCALE_THRESHOLD: u32 = 1280;

fn downscale_bgra_2x(
    src: &[u8],
    width: u32,
    height: u32,
    dst: &mut Vec<u8>,
) -> (u32, u32) {
    let out_w = (width / 2).max(1);
    let out_h = (height / 2).max(1);
    let src_stride = (width as usize) * 4;
    let dst_stride = (out_w as usize) * 4;
    dst.resize(dst_stride * (out_h as usize), 0);
    for y in 0..out_h as usize {
        let r0 = &src[(y * 2) * src_stride..];
        let r1 = &src[(y * 2 + 1) * src_stride..];
        let out_row = &mut dst[y * dst_stride..(y + 1) * dst_stride];
        for ((pixel, top), bottom) in out_row
            .as_chunks_mut::<4>()
            .0
            .iter_mut()
            .zip(r0.as_chunks::<8>().0)
            .zip(r1.as_chunks::<8>().0)
        {
            for c in 0..3 {
                let sum = u16::from(top[c])
                    + u16::from(top[4 + c])
                    + u16::from(bottom[c])
                    + u16::from(bottom[4 + c]);
                pixel[c] = ((sum + 2) >> 2) as u8;
            }
            pixel[3] = 255;
        }
    }
    (out_w, out_h)
}

fn encode_bgra(
    bgra: &[u8],
    width: u32,
    height: u32,
    format: ScreenshotFormat,
    quality: u8,
    scaled: &mut Vec<u8>,
) -> Result<(Vec<u8>, u32, u32)> {
    let should_downscale = width >= 2
        && height >= 2
        && (width > HIDPI_DOWNSCALE_THRESHOLD
            || height > HIDPI_DOWNSCALE_THRESHOLD);
    let (pixels, w, h): (&[u8], u32, u32) = if should_downscale {
        let (sw, sh) = downscale_bgra_2x(bgra, width, height, scaled);
        (scaled.as_mut_slice(), sw, sh)
    } else {
        (bgra, width, height)
    };
    let bytes = match format {
        ScreenshotFormat::Jpeg => {
            ensure!(
                w <= u32::from(u16::MAX) && h <= u32::from(u16::MAX),
                "window too large for JPEG: {w}x{h}"
            );
            let mut out = Vec::with_capacity(32 * 1024);
            let mut enc = Encoder::new(&mut out, quality);
            enc.set_sampling_factor(SamplingFactor::F_2_2);
            enc.encode(pixels, w as u16, h as u16, ColorType::Bgra)?;
            out
        }
        ScreenshotFormat::Png => {
            if !should_downscale {
                scaled.clear();
                scaled.extend_from_slice(bgra);
            }
            for pixel in scaled.as_chunks_mut::<4>().0 {
                pixel.swap(0, 2);
                pixel[3] = 255;
            }
            let mut out = Vec::with_capacity(128 * 1024);
            let mut encoder = png::Encoder::new(&mut out, w, h);
            encoder.set_color(png::ColorType::Rgba);
            encoder.set_depth(png::BitDepth::Eight);
            encoder.set_compression(png::Compression::Fast);
            encoder.write_header()?.write_image_data(scaled)?;
            out
        }
    };
    Ok((bytes, w, h))
}

/// Fast 64-bit full-buffer hash (inspects every byte so single-pixel edits are
/// never missed while running ~10x faster than SipHash on 12 MB HiDPI frames).
fn frame_hash(bytes: &[u8], w: u32, h: u32) -> u64 {
    const K: u64 = 0x517cc1b727220a95;
    let mut acc = ((w as u64) << 32) | (h as u64);
    let (chunks, rem) = bytes.as_chunks::<8>();
    for &chunk in chunks {
        let word = u64::from_ne_bytes(chunk);
        acc = (acc.rotate_left(5) ^ word).wrapping_mul(K);
    }
    if !rem.is_empty() {
        let mut tail = 0u64;
        for (i, &b) in rem.iter().enumerate() {
            tail |= (b as u64) << (i * 8);
        }
        acc = (acc.rotate_left(5) ^ tail).wrapping_mul(K);
    }
    acc ^ (acc >> 33)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_toolbar_repaint_cannot_confirm_a_dialog_or_restart_its_close() {
        let start = Instant::now();
        let frame = |ms, toolbar, dialog| {
            let mut bgra = vec![0; 120 * 120 * 4];
            bgra[..120 * 16 * 4].fill(toolbar);
            bgra[120 * 32 * 4..].fill(dialog);
            Arc::new(RawFrame {
                seq: ms,
                crop: [-10, 10, 120, 120],
                w: 120,
                h: 120,
                origin: [-10, 10],
                copy_us: 0,
                bgra,
                acquired: start + Duration::from_millis(ms),
            })
        };
        let old = frame(0, 0, 0);
        let toolbar = frame(10, 1, 0);
        let fade = frame(20, 1, 2);
        let rect = [0, 42, 100, 80];
        let mut wait = RegionWait::default();
        let open = BTreeMap::from([
            (rect, Change::DialogOpened),
            ([-10, 10, 120, 16], Change::Appeared),
        ]);
        assert_eq!(wait.ready_at(&toolbar, Some(&old), &open), None);
        let mut divider = frame(15, 1, 0);
        Arc::get_mut(&mut divider).unwrap().bgra[80 * 120 * 4..84 * 120 * 4]
            .fill(255);
        assert_eq!(wait.ready_at(&divider, Some(&old), &open), None);
        assert_eq!(
            wait.ready_at(&fade, Some(&old), &open),
            Some(fade.acquired + Duration::from_millis(30))
        );
        let painted = frame(36, 1, 6);
        let ready = wait.ready_at(&painted, Some(&old), &open);
        assert_eq!(ready, Some(painted.acquired + Duration::from_millis(30)));
        assert_eq!(wait.ready_at(&frame(47, 1, 6), Some(&old), &open), ready);
        let blank_button = BTreeMap::from([(rect, Change::ButtonAppeared)]);
        let mut wait = RegionWait::default();
        assert_eq!(wait.ready_at(&toolbar, Some(&old), &blank_button), None);
        let mut with_repaint = blank_button;
        with_repaint.insert([-10, 10, 120, 16], Change::Appeared);
        let mut wait = RegionWait::default();
        assert_eq!(
            wait.ready_at(&toolbar, Some(&old), &with_repaint),
            Some(toolbar.acquired + Duration::from_millis(17))
        );
        let mut wait = RegionWait::default();
        let close = BTreeMap::from([(rect, Change::Disappeared)]);
        let quiet = wait.ready_at(&fade, Some(&old), &close).unwrap();
        assert_eq!(quiet, fade.acquired + Duration::from_millis(34));
        assert_eq!(
            wait.ready_at(&frame(30, 2, 2), Some(&old), &close),
            Some(quiet)
        );
        assert!(
            wait.ready_at(&frame(40, 2, 3), Some(&old), &close).unwrap()
                > quiet
        );
        assert_eq!(
            wait.ready_at(&old, Some(&old), &BTreeMap::new()),
            Some(start)
        );
    }

    #[test]
    fn fast_frame_hash_detects_single_byte_change() {
        let mut buf = vec![0x2a; 4099];
        let base = frame_hash(&buf, 32, 32);
        assert_eq!(base, frame_hash(&buf, 32, 32));
        for idx in [0usize, 17, 2048, 4096, 4098] {
            buf[idx] ^= 1;
            assert_ne!(
                base,
                frame_hash(&buf, 32, 32),
                "missed change at {idx}"
            );
            buf[idx] ^= 1;
        }
    }

    #[test]
    fn downscale_bgra_2x_averages_blocks() {
        // 4x2 BGRA image: left 2x2 block = (40, 80, 120), right 2x2 block = (0, 200, 40)
        let mut src = Vec::new();
        for _y in 0..2 {
            src.extend_from_slice(&[20, 60, 100, 255, 60, 100, 140, 255]);
            src.extend_from_slice(&[0, 200, 40, 255, 0, 200, 40, 255]);
        }
        let mut dst = Vec::new();
        let (w, h) = downscale_bgra_2x(&src, 4, 2, &mut dst);
        assert_eq!((w, h), (2, 1));
        assert_eq!(dst, vec![40, 80, 120, 255, 0, 200, 40, 255]);
    }

    #[test]
    fn rect_hits_any_filters_unrelated_damage() {
        let desktop = RECT {
            left: 0,
            top: 0,
            right: 2048,
            bottom: 1496,
        };
        let watch = vec![[100, 100, 800, 600]];
        // Taskbar damage at bottom of desktop: outside watched window.
        let taskbar = RECT {
            left: 1800,
            top: 1450,
            right: 2048,
            bottom: 1496,
        };
        assert!(!rect_hits_any(&taskbar, desktop, &watch));
        // Touching the edge does not intersect.
        let touching = RECT {
            left: 900,
            top: 100,
            right: 1000,
            bottom: 200,
        };
        assert!(!rect_hits_any(&touching, desktop, &watch));
        // Overlapping damage inside the window intersects.
        let inside = RECT {
            left: 890,
            top: 150,
            right: 920,
            bottom: 180,
        };
        assert!(rect_hits_any(&inside, desktop, &watch));
    }
}
