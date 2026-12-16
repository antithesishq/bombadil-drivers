//! Damage-driven desktop screencast (DXGI Desktop Duplication, with GDI
//! fallback) and JPEG/PNG window encoding.
//!
//! Follows `bombadil-browser` and `bombadil-linux`: a fast DXGI acquire thread
//! watches compositor presents (filtered by dirty rects intersecting the app's
//! windows) to signal frame quiescence immediately, while a separate encoder
//! thread hashes and JPEG-encodes the latest window crop in parallel with UIA
//! tree reads.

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
    pub capture_us: u128,
    pub encode_us: u128,
    pub width: i32,
    pub height: i32,
}

#[derive(Default)]
struct SharedState {
    visual_seq: u64,
    encoded_seq: u64,
    crop: Option<[i32; 4]>,
    watch_rects: Vec<[i32; 4]>,
    encoded_crop: Option<[i32; 4]>,
    latest: Option<ScreenshotBlob>,
    last_hash: Option<u64>,
    pixels_changed_at: Option<Instant>,
    last_prof: ShotProfile,
    dxgi_active: bool,
}

impl SharedState {
    // Duplicate presents don't restart the quiet period. DXGI may stop
    // presenting altogether once the desktop is static.
    fn quiet_at(
        &self,
        start: Instant,
        previous: Option<u64>,
    ) -> Option<Instant> {
        if self.encoded_seq != self.visual_seq || self.last_hash == previous {
            return None;
        }
        Some(self.pixels_changed_at?.max(start) + Duration::from_millis(34))
    }
}

struct RawFrame {
    seq: u64,
    crop: [i32; 4],
    w: u32,
    h: u32,
    copy_us: u128,
}

/// Latest-wins raw BGRA mailbox between the DXGI acquire thread and the
/// background encoder thread. Swapping `Vec<u8>` avoids per-frame allocations
/// and drops superseded intermediate frames automatically.
#[derive(Default)]
struct PendingState {
    frame: Option<RawFrame>,
    bgra: Vec<u8>,
}

/// Background DXGI Desktop Duplication watcher + async encoder, with a
/// reusable-DC GDI fallback for environments where DXGI output duplication is
/// unavailable or the window resized after the last DXGI frame.
pub struct DesktopScreencast {
    shared: Arc<(Mutex<SharedState>, Condvar)>,
    pending: Arc<(Mutex<PendingState>, Condvar)>,
    stop: Arc<AtomicBool>,
    acquire_worker: Option<JoinHandle<()>>,
    encode_worker: Option<JoinHandle<()>>,
    format: ScreenshotFormat,
    quality: u8,
    gdi: GdiCapture,
    pub(crate) last_capture_hash: Option<u64>,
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
        let pending =
            Arc::new((Mutex::new(PendingState::default()), Condvar::new()));
        let stop = Arc::new(AtomicBool::new(false));

        let (acquire_worker, encode_worker) = match DxgiDuplicator::new() {
            Ok(mut dup) => {
                lock_or_recover(&shared.0).dxgi_active = true;
                let encode_worker = if encode {
                    let sh = shared.clone();
                    let pend = pending.clone();
                    let st = stop.clone();
                    Some(thread::spawn(move || {
                        encode_loop(format, quality, &sh, &pend, &st);
                    }))
                } else {
                    None
                };
                let sh = shared.clone();
                let pend = pending.clone();
                let st = stop.clone();
                let acquire_worker = Some(thread::spawn(move || {
                    dxgi_loop(
                        &mut dup,
                        encode,
                        &sh,
                        &pend,
                        &st,
                        on_present.as_deref(),
                    );
                }));
                (acquire_worker, encode_worker)
            }
            Err(err) => {
                eprintln!(
                    "bombadil-windows: DXGI duplication unavailable ({err:#}); using GDI"
                );
                (None, None)
            }
        };

        Self {
            shared,
            pending,
            stop,
            acquire_worker,
            encode_worker,
            format,
            quality,
            gdi: GdiCapture::default(),
            last_capture_hash: None,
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
    pub fn capture_window(
        &mut self,
        hwnd: HWND,
        previous: Option<u64>,
        await_present: bool,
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

        // A present may be a hover repaint or the start of a fade. After a
        // tree change require different pixels and two quiet refresh intervals
        // at 60 Hz. DXGI stops sending frames when the desktop is static.
        let start = Instant::now();
        let mut g = lock_or_recover(&self.shared.0);
        let target = self.min_seq.max(g.visual_seq + u64::from(await_present));
        while g.dxgi_active {
            let now = Instant::now();
            let mut wake = deadline;
            if g.encoded_crop == Some(crop)
                && g.encoded_seq >= target
                && let Some(blob) = &g.latest
            {
                let quiet_at = g.quiet_at(start, previous);
                let stable =
                    quiet_at.is_some_and(|t| t <= now && t <= deadline);
                if stable || (now >= deadline && g.last_hash != previous) {
                    self.last_capture_hash = g.last_hash;
                    *prof = ShotProfile {
                        mode: if stable {
                            "dxgi_cached"
                        } else {
                            "dxgi_unconfirmed"
                        },
                        capture_us: start.elapsed().as_micros(),
                        ..g.last_prof
                    };
                    return Ok((blob.clone(), !stable));
                }
                if let Some(t) = quiet_at {
                    wake = wake.min(t);
                }
            }
            if now >= deadline {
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
        self.last_capture_hash = self.gdi.last_hash;
        Ok((blob, true))
    }
}

impl Drop for DesktopScreencast {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        self.shared.1.notify_all();
        self.pending.1.notify_all();
        if let Some(h) = self.acquire_worker.take() {
            let _ = h.join();
        }
        if let Some(h) = self.encode_worker.take() {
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
    pending: &Arc<(Mutex<PendingState>, Condvar)>,
    stop: &Arc<AtomicBool>,
    on_present: Option<&(dyn Fn() + Send + Sync)>,
) {
    let mut consecutive_errs = 0u8;
    let mut watch_rects_scratch: Vec<[i32; 4]> = Vec::new();
    while !stop.load(Ordering::Acquire) {
        let mut info = DXGI_OUTDUPL_FRAME_INFO::default();
        let mut resource = None;
        let res = unsafe {
            dup.duplication
                .AcquireNextFrame(50, &mut info, &mut resource)
        };
        match res {
            Ok(()) => {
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
                        let mut p = lock_or_recover(&pending.0);
                        std::mem::swap(&mut p.bgra, &mut dup.bgra);
                        p.frame = Some(RawFrame {
                            seq,
                            crop,
                            w,
                            h,
                            copy_us,
                        });
                        pending.1.notify_one();
                    } else {
                        // Crop was unset/off-screen or copy failed; advance
                        // encoded_seq so capture_window falls back to GDI
                        // immediately instead of stalling on the condvar.
                        let mut g = lock_or_recover(&shared.0);
                        if g.encoded_seq < seq {
                            g.encoded_seq = seq;
                            g.encoded_crop = None;
                            shared.1.notify_all();
                        }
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

fn encode_loop(
    format: ScreenshotFormat,
    quality: u8,
    shared: &Arc<(Mutex<SharedState>, Condvar)>,
    pending: &Arc<(Mutex<PendingState>, Condvar)>,
    stop: &Arc<AtomicBool>,
) {
    let mut local_bgra: Vec<u8> = Vec::new();
    let mut scaled: Vec<u8> = Vec::new();
    loop {
        let raw = {
            let g = lock_or_recover(&pending.0);
            let mut g = pending
                .1
                .wait_while(g, |p| {
                    p.frame.is_none() && !stop.load(Ordering::Acquire)
                })
                .unwrap_or_else(|e| e.into_inner());
            if stop.load(Ordering::Acquire) && g.frame.is_none() {
                break;
            }
            let Some(raw) = g.frame.take() else {
                continue;
            };
            std::mem::swap(&mut local_bgra, &mut g.bgra);
            raw
        };

        let expected = (raw.w as usize) * (raw.h as usize) * 4;
        if local_bgra.len() < expected {
            continue;
        }
        let pixels = &mut local_bgra[..expected];
        let hash = frame_hash(pixels, raw.w, raw.h);
        let reuse = {
            let g = lock_or_recover(&shared.0);
            g.last_hash == Some(hash)
                && g.encoded_crop == Some(raw.crop)
                && g.latest.is_some()
        };
        if reuse {
            let mut g = lock_or_recover(&shared.0);
            if raw.seq >= g.encoded_seq {
                g.encoded_seq = raw.seq;
                g.encoded_crop = Some(raw.crop);
                g.last_prof = ShotProfile {
                    mode: "dxgi_dedup",
                    capture_us: raw.copy_us,
                    encode_us: 0,
                    width: g.last_prof.width,
                    height: g.last_prof.height,
                };
                shared.1.notify_all();
            }
        } else {
            let enc_t = Instant::now();
            match encode_bgra(
                pixels,
                raw.w,
                raw.h,
                format,
                quality,
                &mut scaled,
            ) {
                Ok((bytes, out_w, out_h)) => {
                    let enc_us = enc_t.elapsed().as_micros();
                    let mut g = lock_or_recover(&shared.0);
                    if raw.seq >= g.encoded_seq {
                        g.latest = Some(ScreenshotBlob {
                            media_type: format.media_type(),
                            bytes: Arc::new(bytes),
                        });
                        g.last_hash = Some(hash);
                        g.pixels_changed_at = Some(Instant::now());
                        g.encoded_seq = raw.seq;
                        g.encoded_crop = Some(raw.crop);
                        g.last_prof = ShotProfile {
                            mode: "dxgi",
                            capture_us: raw.copy_us,
                            encode_us: enc_us,
                            width: out_w as i32,
                            height: out_h as i32,
                        };
                        shared.1.notify_all();
                    }
                }
                Err(_) => {
                    let mut g = lock_or_recover(&shared.0);
                    if raw.seq > g.encoded_seq {
                        g.encoded_seq = raw.seq;
                        g.encoded_crop = None;
                        shared.1.notify_all();
                    }
                }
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
                capture_us,
                encode_us: 0,
                width: self.last_dim.0,
                height: self.last_dim.1,
            };
            return Ok(blob.clone());
        }

        let enc_t = Instant::now();
        let (bytes, out_w, out_h) = encode_bgra(
            &mut self.bgra,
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
        for x in 0..out_w as usize {
            let sx = x * 8;
            let dx = x * 4;
            for c in 0..3 {
                let sum = u16::from(r0[sx + c])
                    + u16::from(r0[sx + 4 + c])
                    + u16::from(r1[sx + c])
                    + u16::from(r1[sx + 4 + c]);
                out_row[dx + c] = ((sum + 2) >> 2) as u8;
            }
            out_row[dx + 3] = 255;
        }
    }
    (out_w, out_h)
}

fn encode_bgra(
    bgra: &mut [u8],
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
    let (pixels, w, h): (&mut [u8], u32, u32) = if should_downscale {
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
            for pixel in pixels.as_chunks_mut::<4>().0 {
                pixel.swap(0, 2);
                pixel[3] = 255;
            }
            let mut out = Vec::with_capacity(128 * 1024);
            let mut encoder = png::Encoder::new(&mut out, w, h);
            encoder.set_color(png::ColorType::Rgba);
            encoder.set_depth(png::BitDepth::Eight);
            encoder.set_compression(png::Compression::Fast);
            encoder.write_header()?.write_image_data(pixels)?;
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
    fn a_present_alone_does_not_confirm_a_changed_tree() {
        let start = Instant::now();
        let mut frame = SharedState {
            visual_seq: 5,
            encoded_seq: 5,
            last_hash: Some(42),
            pixels_changed_at: Some(start),
            ..SharedState::default()
        };
        assert_eq!(frame.quiet_at(start, Some(42)), None);
        let first = frame.quiet_at(start, None).unwrap();
        frame.visual_seq += 1;
        assert_eq!(frame.quiet_at(start, None), None);
        frame.encoded_seq += 1;
        assert_eq!(frame.quiet_at(start, None), Some(first));
        frame.last_hash = Some(43);
        frame.pixels_changed_at = Some(start + Duration::from_millis(16));
        assert_eq!(
            frame.quiet_at(start, Some(42)),
            Some(first + Duration::from_millis(16))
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
