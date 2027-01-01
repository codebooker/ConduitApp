//! A private handle per direction, per caller. The caller serializes access.
//! The postfilter is deliberately separate from decode so log/ASR get dry PCM.
use crate::{
    p25::{Decoder, Encoder},
    p25_audio::Speaker,
};
use std::panic::{AssertUnwindSafe, catch_unwind};

#[derive(Default)]
struct Voice {
    tx: Option<Encoder>,
    rx: Option<Decoder>,
    speaker: Option<Speaker>,
    wet: bool,
    tail: bool,
}

impl Voice {
    fn speaker(&mut self, pcm: &mut [i16; 160], enabled: bool) {
        if !enabled && self.speaker.is_none() {
            return;
        }
        if self.speaker.is_none() {
            self.wet = enabled;
        }
        let filter = self.speaker.get_or_insert_with(Speaker::default);
        for hop in pcm.chunks_exact_mut(80) {
            let dry = filter.input;
            let wet = filter.hop(hop);
            for (i, s) in hop.iter_mut().enumerate() {
                // Keep the two paths aligned and crossfade a live switch over 10 ms.
                let end = if enabled { wet[i] } else { dry[i] };
                let start = if self.wet { wet[i] } else { dry[i] };
                *s = (((79 - i) as i32 * start as i32 + (i + 1) as i32 * end as i32) / 80) as i16;
            }
            self.wet = enabled;
        }
        self.tail = true;
    }
    fn finish(&mut self, out: &mut [i16; 80]) -> bool {
        if !std::mem::take(&mut self.tail) {
            return false;
        }
        let Some(mut filter) = self.speaker.take() else {
            return false;
        };
        *out = if self.wet {
            filter.hop(&[0; 80])
        } else {
            filter.input
        };
        true
    }
}
#[unsafe(no_mangle)]
extern "C" fn conduit_p25_new() -> *mut Voice {
    Box::into_raw(Box::default())
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_p25_drop(p: *mut Voice) {
    if !p.is_null() {
        drop(unsafe { Box::from_raw(p) })
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_p25_tx(p: *mut Voice, pcm: *const [i16; 160], bits: *mut [u8; 11]) {
    let (Some(v), Some(x), Some(y)) = (unsafe { p.as_mut() }, unsafe { pcm.as_ref() }, unsafe {
        bits.as_mut()
    }) else {
        return;
    };
    *y = catch_unwind(AssertUnwindSafe(|| {
        v.tx.get_or_insert_with(Encoder::default).encode(x)
    }))
    .unwrap_or_default();
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_p25_rx(p: *mut Voice, pcm: *mut [i16; 160], bits: *const [u8; 11]) {
    let (Some(v), Some(x), Some(y)) = (unsafe { p.as_mut() }, unsafe { bits.as_ref() }, unsafe {
        pcm.as_mut()
    }) else {
        return;
    };
    *y = catch_unwind(AssertUnwindSafe(|| {
        v.rx.get_or_insert_with(Decoder::default).decode(*x)
    }))
    .ok()
    .flatten()
    .unwrap_or([0; 160]);
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_p25_listen(p: *mut Voice, pcm: *mut [i16; 160], on: i32) {
    if let (Some(v), Some(y)) = (unsafe { p.as_mut() }, unsafe { pcm.as_mut() }) {
        let _ = catch_unwind(AssertUnwindSafe(|| v.speaker(y, on != 0)));
    }
}
#[unsafe(no_mangle)]
unsafe extern "C" fn conduit_p25_finish(p: *mut Voice, pcm: *mut [i16; 80]) -> i32 {
    if let (Some(v), Some(y)) = (unsafe { p.as_mut() }, unsafe { pcm.as_mut() }) {
        return if catch_unwind(AssertUnwindSafe(|| v.finish(y))).unwrap_or(false) {
            80
        } else {
            0
        };
    }
    0
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn dry_switch_and_tail() {
        let mut v = Voice::default();
        let input = std::array::from_fn(|i| i as i16 * 20);
        let mut x = input;
        v.speaker(&mut x, false);
        assert_eq!(x, input);
        v.speaker(&mut x, true);
        assert_eq!(x[..80], [0; 80]);
        assert_eq!(x[80..], input[..80]);
        v.speaker(&mut x, false);
        assert_eq!(x[..80], input[80..]);
        let mut last = [0; 80];
        assert_eq!(unsafe { conduit_p25_finish(&mut v, &mut last) }, 80);
        assert_eq!(last, input[..80]);
        assert_eq!(unsafe { conduit_p25_finish(&mut v, &mut last) }, 0);
    }
    #[test]
    fn preserves_frame_contract() {
        let mut tx = Voice::default();
        let mut rx = Voice::default();
        for k in 0..50 {
            let input =
                std::array::from_fn(|i| (((k * 160 + i) as f64 * 0.18).sin() * 9000.) as i16);
            let mut bits = [0; 11];
            let mut pcm = [0; 160];
            unsafe {
                conduit_p25_tx(&mut tx, &input, &mut bits);
                conduit_p25_rx(&mut rx, &mut pcm, &bits);
            }
            assert!(bits[0] & 252 <= 204);
            let dry = pcm;
            rx.speaker(&mut pcm, true);
            assert!(rx.tail);
            if k > 10 {
                assert!(dry.iter().any(|v| *v != 0))
            }
        }
    }
}
