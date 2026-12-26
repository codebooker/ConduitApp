//! Configurable two-word FEC stage. No radio-specific permutation or mask is supplied.
use crate::{Frame, golay, pack, unpack};

/// Position of each logical bit in a 72-bit frame, counted from the first MSB.
/// Logical order: extended Golay word, second word, unprotected tail.
pub struct Layout([usize; 72]);

#[derive(Debug, PartialEq, Eq)]
pub struct Recovered<const N: usize> {
    pub bits: [u8; N],
    /// Distances to the decoded words. A small distance does not guarantee correct decoding.
    pub distances: [u32; 2],
}

fn number(bits: &[u8]) -> u32 {
    bits.iter().fold(0, |acc, &b| acc * 2 + u32::from(b))
}

fn write(value: u32, bits: &mut [u8]) {
    for (i, b) in bits.iter_mut().rev().enumerate() {
        *b = ((value >> i) & 1) as u8;
    }
}

impl Layout {
    /// Write rows left to right, then read columns top to bottom.
    /// The inverse is deinterleave, or transpose to the opposite dimensions.
    pub fn rectangle(rows: usize, columns: usize) -> Option<Self> {
        if rows.checked_mul(columns) != Some(72) {
            return None;
        }
        Self::new(std::array::from_fn(|j| (j % columns) * rows + j / columns))
    }
    pub fn transpose(&self, frame: &Frame) -> Frame {
        self.interleave(&unpack::<72>(frame).unwrap()).unwrap()
    }
    pub fn untranspose(&self, frame: &Frame) -> Frame {
        pack(&self.deinterleave(frame)).unwrap()
    }

    pub fn new(positions: [usize; 72]) -> Option<Self> {
        let mut used = [false; 72];
        for p in positions {
            if p >= 72 || used[p] {
                return None;
            }
            used[p] = true;
        }
        Some(Self(positions))
    }

    pub fn interleave(&self, bits: &[u8; 72]) -> Option<Frame> {
        if bits.iter().any(|&b| b > 1) {
            return None;
        }
        let mut tx = [0; 72];
        for (&p, &bit) in self.0.iter().zip(bits) {
            tx[p] = bit;
        }
        pack(&tx)
    }

    pub fn deinterleave(&self, frame: &Frame) -> [u8; 72] {
        let tx = unpack::<72>(frame).expect("a Frame has exactly 72 bits");
        self.0.map(|p| tx[p])
    }

    /// N=49 selects 24+23+25, N=48 selects 24+24+24.
    /// The supplied function maps the first 12 bits to a second-word XOR mask.
    pub fn encode<const N: usize>(
        &self,
        bits: &[u8; N],
        mask: impl FnOnce(u16) -> u32,
    ) -> Option<Frame> {
        if !matches!(N, 48 | 49) || bits.iter().any(|&b| b > 1) {
            return None;
        }
        let first = number(&bits[..12]) as u16;
        let second = number(&bits[12..24]) as u16;
        let x = mask(first);
        let end = 96 - N;
        if x >= 1 << (end - 24) {
            return None;
        }
        let mut raw = [0; 72];
        write(golay::encode24(first), &mut raw[..24]);
        let code = if N == 49 {
            golay::encode23(second)
        } else {
            golay::encode24(second)
        };
        write(code ^ x, &mut raw[24..end]);
        raw[end..].copy_from_slice(&bits[24..]);
        self.interleave(&raw)
    }

    pub fn decode<const N: usize>(
        &self,
        frame: &Frame,
        mask: impl FnOnce(u16) -> u32,
    ) -> Option<Recovered<N>> {
        if !matches!(N, 48 | 49) {
            return None;
        }
        let raw = self.deinterleave(frame);
        let end = 96 - N;
        let (first, a) = golay::decode24(number(&raw[..24]))?;
        let code = number(&raw[24..end]) ^ mask(first);
        let (second, b) = if N == 49 {
            golay::decode23(code)
        } else {
            golay::decode24(code)
        }?;
        let mut bits = [0; N];
        write(first.into(), &mut bits[..12]);
        write(second.into(), &mut bits[12..24]);
        bits[24..].copy_from_slice(&raw[end..]);
        Some(Recovered {
            bits,
            distances: [a, b],
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn exercise<const N: usize>() {
        let layout = Layout::new(std::array::from_fn(|i| i * 5 % 72)).unwrap();
        let mask = |x: u16| u32::from(x) * 13;
        let input = std::array::from_fn::<_, N, _>(|i| (i % 3 == 1) as u8);
        let frame = layout.encode(&input, mask).unwrap();
        for i in 0..72 {
            let mut noisy = frame;
            let p = layout.0[i];
            noisy[p / 8] ^= 128 >> (p % 8);
            let result = layout.decode::<N>(&noisy, mask).unwrap();
            let mut expected = input;
            if i >= 96 - N {
                expected[i - (96 - N) + 24] ^= 1;
            }
            assert_eq!(result.bits, expected);
            assert_eq!(
                result.distances,
                [(i < 24) as u32, (24..96 - N).contains(&i) as u32]
            );
        }
    }
    #[test]
    fn profiles() {
        exercise::<48>();
        exercise::<49>();
        assert!(Layout::new([0; 72]).is_none());
        assert!(Layout::new([72; 72]).is_none());
    }
}
