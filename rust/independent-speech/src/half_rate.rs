//! Half-rate logical code vectors, before interleaving. See US12451151B2.
use crate::{
    Frame,
    channel::{Layout, Recovered},
};

/// R[0] at bit 22, for a 12-bit first information word.
pub fn modulation(first: u16) -> u32 {
    modulation_bits(first, 23)
}

pub(crate) fn modulation_bits(first: u16, count: u8) -> u32 {
    let mut state = first << 4;
    let mut r = 0;
    for _ in 0..count {
        state = state.wrapping_mul(173).wrapping_add(13849);
        r = (r << 1) | u32::from(state >> 15);
    }
    r
}

fn logical() -> Layout {
    Layout::new(std::array::from_fn(|i| i)).unwrap()
}

pub fn protect(bits: &[u8; 49]) -> Option<Frame> {
    logical().encode(bits, modulation)
}
pub fn recover(frame: &Frame) -> Option<Recovered<49>> {
    logical().decode(frame, modulation)
}

/// A and I are already quantized amplitude and frequency indices.
pub fn tone_bits(a: u8, i: u8) -> Option<[u8; 49]> {
    if a >= 128 || !matches!(i,5..=122|128..=163) {
        return None;
    }
    let mut bits = [0; 49];
    bits[..6].fill(1);
    for k in 0..6 {
        bits[6 + k] = a >> (6 - k) & 1;
    }
    for k in 0..32 {
        bits[12 + k] = i >> (7 - k % 8) & 1;
    }
    bits[44] = a & 1;
    Some(bits)
}
pub fn tone(a: u8, i: u8) -> Option<Frame> {
    protect(&tone_bits(a, i)?)
}

/// Accept only exact tone payloads after Golay correction.
pub fn parse_tone(frame: &Frame) -> Option<(u8, u8)> {
    let bits = recover(frame)?.bits;
    let value = |s: &[u8]| s.iter().fold(0u8, |x, &b| x * 2 + b);
    let a = value(&bits[6..12]) * 2 + bits[44];
    let i = value(&bits[12..20]);
    (tone_bits(a, i)? == bits).then_some((a, i))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn all_tones() {
        let mut count = 0;
        for a in 0..128 {
            for i in 0..=255 {
                if let Some(frame) = tone(a, i) {
                    count += 1;
                    assert_eq!(parse_tone(&frame), Some((a, i)));
                }
            }
        }
        assert_eq!(count, 128 * (118 + 36));
        assert!(tone(128, 5).is_none());
    }
    #[test]
    fn fields() {
        let bits = tone_bits(1, 0x20).unwrap();
        let ones: Vec<_> = bits
            .iter()
            .enumerate()
            .filter_map(|(i, &b)| (b == 1).then_some(i))
            .collect();
        assert_eq!(ones, [0, 1, 2, 3, 4, 5, 14, 22, 30, 38, 44]);
        let mut c = tone(1, 32).unwrap();
        c[0] ^= 0xe0;
        c[3] ^= 0x81;
        assert_eq!(parse_tone(&c), Some((1, 32)));
        c[8] ^= 1;
        assert_eq!(parse_tone(&c), None);
    }
}
