use super::*;
use independent_speech::{channel::Layout, half_rate};
fn pack(bits: &[u8; 49]) -> Option<[u8; 9]> {
    Layout::rectangle(4, 18)?.encode(bits, half_rate::modulation)
}
fn unpack(word: &[u8; 9]) -> Option<[u8; 49]> {
    Some(
        Layout::rectangle(4, 18)?
            .decode(word, half_rate::modulation)?
            .bits,
    )
}
// Fixed-size buffers at the Swift and JNI boundaries. Include reserved
// payloads in the transport layer; speech validity is checked on decode.
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_pack49(bits: *const [u8; 49], word: *mut [u8; 9]) -> i32 {
    let (Some(src), Some(dst)) = (unsafe { bits.as_ref() }, unsafe { word.as_mut() }) else {
        return -1;
    };
    match pack(src) {
        Some(x) => {
            *dst = x;
            0
        }
        None => {
            *dst = [0; 9];
            -1
        }
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_unpack49(word: *const [u8; 9], bits: *mut [u8; 49]) -> i32 {
    let (Some(src), Some(dst)) = (unsafe { word.as_ref() }, unsafe { bits.as_mut() }) else {
        return -1;
    };
    match unpack(src) {
        Some(x) => {
            *dst = x;
            0
        }
        None => {
            *dst = [0; 49];
            -1
        }
    }
}
const OPEN: [[u8; 9]; 3] = [
    [245, 170, 197, 97, 81, 80, 120, 203, 111],
    [196, 153, 199, 99, 83, 84, 8, 235, 127],
    [151, 235, 128, 101, 49, 40, 188, 207, 167],
];
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_encode49(
    p: *mut std::ffi::c_void,
    samples: *const i16,
    dst: *mut [u8; 49],
) -> i32 {
    let Some(out) = (unsafe { dst.as_mut() }) else {
        return -1;
    };
    match unsafe { conduit_r2_trial_word(p, samples, out.as_mut_ptr()) } {
        1 => {
            out[40..44].rotate_left(1);
            0
        }
        0 => {
            let enc = unsafe { &mut *p.cast::<Encoder>() };
            let Some(frame) = OPEN.get(enc.lead) else {
                return -1;
            };
            let Some(bits) = unpack(frame) else { return -1 };
            *out = bits;
            enc.lead += 1;
            0
        }
        _ => -1,
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn channel_round_trip() {
        for i in 0..=49 {
            let b = std::array::from_fn(|j| u8::from(j == i || i == 49));
            assert_eq!(unpack(&pack(&b).unwrap()), Some(b));
        }
        for w in OPEN {
            assert_eq!(pack(&unpack(&w).unwrap()), Some(w));
        }
        assert!(pack(&[2; 49]).is_none());
    }
}
