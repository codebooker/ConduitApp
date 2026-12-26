#![forbid(unsafe_code)]
//! Voice transport and parameterized channel coding. See README for boundaries.
pub type Frame = [u8; 9];

/// Read N leading bits. Extra bits, including byte padding, are ignored.
pub fn unpack<const N: usize>(bytes: &[u8]) -> Option<[u8; N]> {
    if bytes.len() < N.div_ceil(8) {
        return None;
    }
    Some(std::array::from_fn(|i| bytes[i / 8] >> (7 - i % 8) & 1))
}

/// Require exactly 8*N binary elements.
pub fn pack<const N: usize>(bits: &[u8]) -> Option<[u8; N]> {
    if bits.len() != N.checked_mul(8)? {
        return None;
    }
    let mut bytes = [0; N];
    for (i, &bit) in bits.iter().enumerate() {
        if bit > 1 {
            return None;
        }
        bytes[i / 8] |= bit << (7 - i % 8);
    }
    Some(bytes)
}

pub mod dstar {
    /// Experimental channel reconstruction consistent with JARL §6.6.
    /// The 48 inputs are priority-ordered bits, not PCM or speech fields.
    pub fn encode(bits: &[u8; 48]) -> Option<Frame> {
        channel::Layout::rectangle(6, 12)?.encode(bits, |v| half_rate::modulation_bits(v, 24))
    }
    pub fn decode(frame: &Frame) -> Option<[u8; 48]> {
        Some(recover(frame)?.bits)
    }
    pub fn recover(frame: &Frame) -> Option<channel::Recovered<48>> {
        channel::Layout::rectangle(6, 12)?.decode(frame, |v| half_rate::modulation_bits(v, 24))
    }
    /// JARL STD 7.0 section 6.6 fixed packet-loss no-sound pattern, in document byte order.
    pub const NO_SOUND: Frame = [0x9e, 0x8d, 0x32, 0x88, 0x26, 0x1a, 0x3f, 0x61, 0xe8];
    pub fn is_no_sound(frame: &Frame) -> bool {
        frame == &NO_SOUND
    }

    use super::*;
    /// Inputs are in transmission order, first bit in MSB.
    pub const GMSK_SYNC: [u8; 3] = [0xaa, 0xb4, 0x68];
    pub fn join(voice: Frame, data: [u8; 3]) -> [u8; 12] {
        let mut packet = [0; 12];
        packet[..9].copy_from_slice(&voice);
        packet[9..].copy_from_slice(&data);
        packet
    }
    pub fn split(packet: &[u8; 12]) -> (Frame, [u8; 3]) {
        (
            packet[..9].try_into().unwrap(),
            packet[9..].try_into().unwrap(),
        )
    }
}

pub mod dmr {
    use super::*;
    pub fn join(frames: &[Frame; 3], centre: [u8; 6]) -> [u8; 33] {
        let mut burst = [0; 33];
        let voice = frames.as_flattened();
        burst[..14].copy_from_slice(&voice[..14]);
        burst[19..].copy_from_slice(&voice[13..]);
        // Centre signalling begins in the low nibble of byte 13.
        for (i, b) in centre.into_iter().enumerate() {
            burst[13 + i] = (burst[13 + i] & 0xf0) | (b >> 4);
            burst[14 + i] = (burst[14 + i] & 0x0f) | (b << 4);
        }
        burst
    }
    pub fn split(burst: &[u8; 33]) -> ([Frame; 3], [u8; 6]) {
        let mut frames = [[0; 9]; 3];
        let voice = frames.as_flattened_mut();
        voice[..13].copy_from_slice(&burst[..13]);
        voice[13] = (burst[13] & 0xf0) | (burst[19] & 0x0f);
        voice[14..].copy_from_slice(&burst[20..]);
        (
            frames,
            std::array::from_fn(|i| (burst[i + 13] << 4) | (burst[i + 14] >> 4)),
        )
    }
}

pub mod golay {
    /// Systematic 23-bit word, leading coefficient first.
    pub fn encode23(data: u16) -> u32 {
        assert!(data < 4096);
        let information = u32::from(data) << 11;
        information | syndrome(information)
    }

    const fn syndrome(mut rem: u32) -> u32 {
        let mut shift = 12;
        while shift > 0 {
            shift -= 1;
            if rem & (1 << (shift + 11)) != 0 {
                rem ^= 0o6165 << shift;
            }
        }
        rem
    }
    pub fn encode24(data: u16) -> u32 {
        let w = encode23(data);
        (w << 1) | (w.count_ones() % 2)
    }
    // All 2048 syndromes have exactly one error of weight zero through three.
    // Repeated positions produce the lower-weight masks.
    static ERRORS: [u32; 2048] = {
        let mut errors = [0; 2048];
        let mut a = 1;
        while a < 1 << 23 {
            let mut b = 1;
            while b <= a {
                let mut c = 1;
                while c <= b {
                    let mask = a | b | c;
                    errors[syndrome(mask) as usize] = mask;
                    c <<= 1;
                }
                b <<= 1;
            }
            a <<= 1;
        }
        errors
    };
    pub fn decode23(word: u32) -> Option<(u16, u32)> {
        if word >= 1 << 23 {
            return None;
        }
        let mask = ERRORS[syndrome(word) as usize];
        Some((((word ^ mask) >> 11) as u16, mask.count_ones()))
    }
    pub fn decode24(word: u32) -> Option<(u16, u32)> {
        let (data, distance) = decode23(word >> 1)?;
        // Extended codewords have even weight. The parity mismatch after
        // correcting the upper 23 bits is an error in the final bit.
        let total = distance + ((word.count_ones() ^ distance) & 1);
        (total <= 3).then_some((data, total))
    }
}

#[cfg(test)]
mod tests {
    use super::{golay::*, *};
    #[test]
    fn boundary() {
        let mut frames = [[0; 9]; 3];
        frames[1][4] = 0xab;
        let centre = [0x12, 0x34, 0x56, 0x78, 0x9a, 0xbc];
        let burst = dmr::join(&frames, centre);
        assert_eq!(&burst[13..20], &[0xa1, 0x23, 0x45, 0x67, 0x89, 0xab, 0xcb]);
        assert_eq!(dmr::split(&burst), (frames, centre))
    }
    #[test]
    fn walking_one() {
        for i in 0..264 {
            let mut packet = [0; 33];
            packet[i / 8] = 1 << (i % 8);
            let (f, c) = dmr::split(&packet);
            assert_eq!(dmr::join(&f, c), packet);
            let p: [u8; 12] = packet[..12].try_into().unwrap();
            let (v, d) = dstar::split(&p);
            assert_eq!(dstar::join(v, d), p);
        }
    }
    #[test]
    fn distance() {
        assert_eq!((1..4096).map(|i| encode23(i).count_ones()).min(), Some(7));
        assert_eq!((1..4096).map(|i| encode24(i).count_ones()).min(), Some(8));
    }
    #[test]
    fn malformed() {
        assert_eq!(unpack::<9>(&[255]), None);
        assert_eq!(unpack::<3>(&[0xa0, 0]), Some([1, 0, 1]));
        assert_eq!(pack::<1>(&[0; 9]), None);
        assert_eq!(pack::<1>(&[0; 7]), None);
        assert_eq!(pack::<0>(&[]), Some([]));
        assert_eq!(unpack::<0>(&[]), Some([]));
        for v in 2..=255 {
            let mut bad = [0; 8];
            bad[7] = v;
            assert_eq!(pack::<1>(&bad), None);
        }
        assert_eq!(decode23(1 << 23), None);
        assert_eq!(decode24(1 << 24), None);
    }
    #[test]
    fn recovery() {
        let mut masks = vec![0u32];
        for i in 0..24 {
            for j in 0..masks.len() {
                if masks[j].count_ones() < 3 {
                    masks.push(masks[j] | (1 << i));
                }
            }
        }
        assert_eq!(masks.len(), 2325);
        for data in 0..4096 {
            let word = encode24(data);
            for &mask in &masks {
                let expected = Some((data, mask.count_ones()));
                assert_eq!(decode24(word ^ mask), expected);
                if mask < 1 << 23 {
                    assert_eq!(decode23((word >> 1) ^ mask), expected);
                }
            }
        }
        for i in 0..24 {
            for j in 0..i {
                for k in 0..j {
                    for l in 0..k {
                        assert_eq!(decode24((1 << i) | (1 << j) | (1 << k) | (1 << l)), None);
                    }
                }
            }
        }
    }
}
pub mod channel;
pub mod half_rate;
pub mod pcm;
pub mod voice;
