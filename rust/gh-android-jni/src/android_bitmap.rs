//! Zero-copy Android `Bitmap` pixel locking via NDK `libjnigraphics.so`.
//!
//! Uses direct FFI to `<android/bitmap.h>` so no C bindgen step is required.

#![cfg_attr(not(target_os = "android"), allow(dead_code, unused_imports))]

use std::ffi::c_void;

pub const ANDROID_BITMAP_RESULT_SUCCESS: i32 = 0;
pub const ANDROID_BITMAP_FORMAT_RGBA_8888: i32 = 1;

#[repr(C)]
#[derive(Debug, Default, Clone, Copy)]
pub struct AndroidBitmapInfo {
    pub width: u32,
    pub height: u32,
    pub stride: u32,
    pub format: i32,
    pub flags: u32,
}

#[cfg(target_os = "android")]
#[link(name = "jnigraphics")]
unsafe extern "C" {
    fn AndroidBitmap_getInfo(
        env: *mut c_void,
        jbitmap: *mut c_void,
        info: *mut AndroidBitmapInfo,
    ) -> i32;

    fn AndroidBitmap_lockPixels(
        env: *mut c_void,
        jbitmap: *mut c_void,
        addr_ptr: *mut *mut c_void,
    ) -> i32;

    fn AndroidBitmap_unlockPixels(env: *mut c_void, jbitmap: *mut c_void) -> i32;
}

/// RAII guard that locks an Android `Bitmap`'s pixel buffer for zero-copy reading
/// and guarantees `AndroidBitmap_unlockPixels` runs when dropped.
#[cfg(target_os = "android")]
pub struct LockedAndroidBitmap {
    env: *mut c_void,
    jbitmap: *mut c_void,
    pub info: AndroidBitmapInfo,
    pixels: *const u8,
    byte_len: usize,
}

#[cfg(target_os = "android")]
impl LockedAndroidBitmap {
    /// Locks an `ARGB_8888` Android `Bitmap` for read-only zero-copy access.
    ///
    /// # Safety
    /// `env` must be a valid `JNIEnv*` for the current thread and `jbitmap` must be a
    /// non-null local or global JNI reference to an `android.graphics.Bitmap`.
    pub unsafe fn lock(env: *mut c_void, jbitmap: *mut c_void) -> Result<Self, String> {
        if env.is_null() || jbitmap.is_null() {
            return Err("null JNI env or Bitmap reference".to_owned());
        }

        let mut info = AndroidBitmapInfo::default();
        let rc = unsafe { AndroidBitmap_getInfo(env, jbitmap, &mut info) };
        if rc != ANDROID_BITMAP_RESULT_SUCCESS {
            return Err(format!("AndroidBitmap_getInfo failed with code {rc}"));
        }
        if info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 {
            return Err(format!(
                "unsupported Android Bitmap format {} (expected ARGB_8888 / RGBA_8888 = {})",
                info.format, ANDROID_BITMAP_FORMAT_RGBA_8888
            ));
        }
        if info.width == 0 || info.height == 0 || info.stride == 0 {
            return Err(format!(
                "invalid Bitmap dimensions {}x{} (stride {})",
                info.width, info.height, info.stride
            ));
        }

        let mut raw_ptr: *mut c_void = std::ptr::null_mut();
        let lock_rc = unsafe { AndroidBitmap_lockPixels(env, jbitmap, &mut raw_ptr) };
        if lock_rc != ANDROID_BITMAP_RESULT_SUCCESS || raw_ptr.is_null() {
            return Err(format!("AndroidBitmap_lockPixels failed with code {lock_rc}"));
        }

        let byte_len = (info.stride as usize)
            .checked_mul(info.height as usize)
            .ok_or_else(|| {
                let _ = unsafe { AndroidBitmap_unlockPixels(env, jbitmap) };
                "Bitmap byte size overflow".to_owned()
            })?;

        Ok(Self {
            env,
            jbitmap,
            info,
            pixels: raw_ptr as *const u8,
            byte_len,
        })
    }

    /// Returns a zero-copy byte slice over the locked RGBA8888 pixel buffer.
    pub fn as_bytes(&self) -> &[u8] {
        // SAFETY: `self.pixels` is valid for `self.byte_len` bytes while locked.
        unsafe { std::slice::from_raw_parts(self.pixels, self.byte_len) }
    }
}

#[cfg(target_os = "android")]
impl Drop for LockedAndroidBitmap {
    fn drop(&mut self) {
        unsafe {
            let _ = AndroidBitmap_unlockPixels(self.env, self.jbitmap);
        }
    }
}
