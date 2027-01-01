use speech_private::horizon::Horizon;
struct Encoder {
    lead: usize,
    enc: Horizon,

    scale: f64,
}
#[unsafe(no_mangle)]
pub extern "C" fn conduit_r2_trial_new() -> *mut std::ffi::c_void {
    Horizon::period(2).map_or(std::ptr::null_mut(), |enc| {
        Box::into_raw(Box::new(Encoder {
            lead: 0,
            enc,
            scale: 10f64.powf(-5.5 / 20.),
        }))
        .cast()
    })
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn conduit_r2_trial_free(p: *mut std::ffi::c_void) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p.cast::<Encoder>()) });
    }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn conduit_r2_trial_word(
    p: *mut std::ffi::c_void,
    src: *const i16,
    dst: *mut u8,
) -> i32 {
    if p.is_null() || src.is_null() || dst.is_null() {
        return -1;
    }
    let state = unsafe { &mut *p.cast::<Encoder>() };
    let pcm = unsafe { std::slice::from_raw_parts(src, 160) };
    let out = unsafe { std::slice::from_raw_parts_mut(dst, 49) };
    let x = std::array::from_fn(|i| (f64::from(pcm[i]) * state.scale).round() as i16);
    match state.enc.push(x) {
        Some(idx) => {
            let Some(bits) = idx.bits() else { return -1 };
            out.copy_from_slice(&bits);
            1
        }
        None => 0,
    }
}
use speech_private::dstar_tx::tracking::Tracking as Short;
#[unsafe(no_mangle)]
pub extern "C" fn conduit_r2_star_new() -> *mut Short {
    Box::into_raw(Box::new(Short::default()))
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn conduit_r2_star_free(p: *mut Short) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p) })
    }
}
#[unsafe(no_mangle)]
pub unsafe extern "C" fn conduit_r2_star_word(p: *mut Short, src: *const i16, dst: *mut u8) -> i32 {
    if p.is_null() || src.is_null() || dst.is_null() {
        return -1;
    }
    let samples = unsafe { std::slice::from_raw_parts(src, 160) };
    let state = unsafe { &mut *p };
    let x =
        std::array::from_fn(|i| (f64::from(samples[i]) * 10f64.powf(-2.2 / 20.)).round() as i16);
    let cutoff = if cfg!(feature = "dstar-656") { 60. } else { 100. };
    if let Some(bits) = state.push(x, cutoff, 33) {
        unsafe { std::slice::from_raw_parts_mut(dst, 9) }.copy_from_slice(&bits);
        1
    } else {
        0
    }
}
use speech_private::{dstar_rx, receive};
enum Rx {
    Star(dstar_rx::Receiver),
    Half(receive::Receiver),
}
#[unsafe(no_mangle)]
extern "C" fn conduit_r2_rx_init(profile: u8) -> *mut Rx {
    let rx = if profile == 1 {
        Some(Rx::Star(dstar_rx::Receiver::mobile()))
    } else {
        let native = if cfg!(feature = "voice-650-654") { 654 } else { 583 };
        receive::Receiver::candidate_ext(if profile == 2 { native } else { 2 }).map(Rx::Half)
    };
    rx.map_or(std::ptr::null_mut(), |r| Box::into_raw(Box::new(r)))
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_r2_rx_drop(p: *mut Rx) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p) })
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_r2_rx_frame(p: *mut Rx, src: *const u8, len: usize, dst: *mut i16) {
    if dst.is_null() {
        return;
    }
    let out = unsafe { std::slice::from_raw_parts_mut(dst, 160) };
    out.fill(0);
    if p.is_null() || src.is_null() {
        return;
    }
    let rx = unsafe { &mut *p };
    let frame = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| match (rx, len) {
        (Rx::Star(s), 9) => s.decode(unsafe { &*src.cast::<[u8; 9]>() }),
        (Rx::Half(s), 9) => s.decode_dmr(unsafe { &*src.cast::<[u8; 9]>() }),
        (Rx::Half(s), 49) => s.decode49(unsafe { &*src.cast::<[u8; 49]>() }),
        _ => [0; 160],
    }));
    if let Ok(samples) = frame {
        out.copy_from_slice(&samples)
    }
}
mod mobile;

#[cfg(feature = "p25-rust")]
pub use speech_private::p25;
pub mod p25_audio;
#[cfg(feature = "p25-rust")]
mod p25_bridge;
