use std::{
    ffi::CString,
    fs::File,
    hash::{DefaultHasher, Hasher},
    os::fd::{FromRawFd, OwnedFd},
    sync::Arc,
};

use anyhow::{Result, ensure};
use jpeg_encoder::{ColorType, Encoder, SamplingFactor};

pub const DEFAULT_JPEG_QUALITY: u8 = 50;

#[derive(Clone, Debug)]
pub struct ScreenshotBlob {
    pub media_type: &'static str,
    pub bytes: Arc<Vec<u8>>,
}

pub(crate) fn create_memfd(name: &str) -> Result<File> {
    let c = CString::new(name)?;
    let fd = unsafe {
        libc::syscall(libc::SYS_memfd_create, c.as_ptr(), libc::MFD_CLOEXEC)
    };
    ensure!(fd >= 0, std::io::Error::last_os_error());
    Ok(File::from(unsafe { OwnedFd::from_raw_fd(fd as i32) }))
}

pub(crate) fn encode_jpeg_with_cap(
    pixels: &[u8],
    w: u32,
    h: u32,
    ct: ColorType,
    quality: u8,
    initial_cap: usize,
) -> Result<ScreenshotBlob> {
    let mut out = Vec::with_capacity(initial_cap);
    let mut enc = Encoder::new(&mut out, quality);
    enc.set_sampling_factor(SamplingFactor::F_2_2);
    enc.encode(pixels, w as u16, h as u16, ct)?;
    Ok(ScreenshotBlob {
        media_type: "image/jpeg",
        bytes: Arc::new(out),
    })
}

pub(crate) fn frame_hash(bytes: &[u8], w: u32, h: u32) -> u64 {
    let mut h_ = DefaultHasher::new();
    h_.write_u32(w);
    h_.write_u32(h);
    h_.write(bytes);
    h_.finish()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fast_frame_hash_detects_single_byte_change() {
        let mut f = vec![0xAB_u8; 4099];
        let h1 = frame_hash(&f, 1, 1);
        assert_eq!(h1, frame_hash(&f, 1, 1));
        f[4098] ^= 1;
        assert_ne!(h1, frame_hash(&f, 1, 1));
    }
}
