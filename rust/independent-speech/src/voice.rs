//! Logical half-rate voice parameter fields, per US8359197B2.
//! Quantizer indices only. No reconstruction codebooks.
use crate::{Frame, half_rate};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Indices {
    pub pitch: u8,
    pub voicing: u8,
    pub gain: u8,
    pub prba13: u16,
    pub prba47: u8,
    pub hoc: [u8; 4],
}

/// Widths of the leading and trailing parts of each group in transmission priority.
/// Group indices: pitch, voicing, gain, PRBA13, PRBA47, HOC0..3.
fn fields(mut visit: impl FnMut(usize, usize, usize)) {
    let low = [3, 1, 1, 1, 3, 1, 1, 1, 2];
    for (group, width) in [4, 4, 4, 8, 4, 4, 3, 3, 1].into_iter().enumerate() {
        visit(group, low[group], width);
    }
    for group in [1, 2, 0, 3, 4, 5, 6, 7, 8] {
        visit(group, 0, low[group]);
    }
}

impl Indices {
    pub fn bits(self) -> Option<[u8; 49]> {
        let h = self.hoc.map(u16::from);
        let values = [
            self.pitch.into(),
            self.voicing.into(),
            self.gain.into(),
            self.prba13,
            self.prba47.into(),
            h[0],
            h[1],
            h[2],
            h[3],
        ];
        if values
            .iter()
            .zip([119, 31, 31, 511, 127, 31, 15, 15, 7])
            .any(|(&v, max)| v > max)
        {
            return None;
        }
        let mut bits = [0; 49];
        let mut pos = 0;
        fields(|group, shift, width| {
            for bit in (shift..shift + width).rev() {
                bits[pos] = ((values[group] >> bit) & 1) as u8;
                pos += 1;
            }
        });
        Some(bits)
    }
    pub fn from_bits(bits: &[u8; 49]) -> Option<Self> {
        if bits.iter().any(|&b| b > 1) {
            return None;
        }
        let mut values = [0u16; 9];
        let mut pos = 0;
        fields(|group, shift, width| {
            for bit in (shift..shift + width).rev() {
                values[group] |= (bits[pos] as u16) << bit;
                pos += 1;
            }
        });
        let v = values.map(|n| n as u8);
        (v[0] <= 119).then_some(Self {
            pitch: v[0],
            voicing: v[1],
            gain: v[2],
            prba13: values[3],
            prba47: v[4],
            hoc: [v[5], v[6], v[7], v[8]],
        })
    }
    pub fn protect(self) -> Option<Frame> {
        half_rate::protect(&self.bits()?)
    }
    pub fn recover(frame: &Frame) -> Option<Self> {
        let recovered = half_rate::recover(frame)?;
        if recovered.distances.iter().sum::<u32>() >= 6 {
            return None;
        }
        Self::from_bits(&recovered.bits)
    }
}

pub fn pitch_index(hz: f64) -> Option<u8> {
    if !hz.is_finite() || hz <= 0. {
        return None;
    }
    let f = hz / 8000.;
    Some(if f > 0.0503 {
        0
    } else if f < 0.00811 {
        119
    } else {
        (-195.626 - 45.368 * f.log2()).floor().clamp(0., 119.) as u8
    })
}

/// Geometric midpoint of the unsaturated pitch interval, not a table lookup.
pub fn pitch_center(index: u8) -> Option<f64> {
    (index <= 119).then(|| 8000. * 2f64.powf(-(index as f64 + 0.5 + 195.626) / 45.368))
}

/// Unquantized gain and prediction residual, in log2 units.
pub fn gain(magnitudes: &[f64], prior: f64) -> Option<(f64, f64)> {
    if !prior.is_finite()
        || magnitudes.is_empty()
        || magnitudes.iter().any(|&m| !m.is_finite() || m <= 0.)
    {
        return None;
    }
    let l = magnitudes.len() as f64;
    let g = magnitudes.iter().map(|x| x.log2()).sum::<f64>() / l + 0.5 * l.log2();
    Some((g, g - 0.5 * prior))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn mapped() {
        for pos in 0..49 {
            let mut bits = [0; 49];
            bits[pos] = 1;
            let v = Indices::from_bits(&bits).unwrap();
            assert_eq!(v.bits(), Some(bits));
            assert_eq!(Indices::recover(&v.protect().unwrap()), Some(v));
        }
        let v = Indices {
            pitch: 1,
            voicing: 1,
            gain: 1,
            prba13: 1,
            prba47: 1,
            hoc: [1; 4],
        };
        let bits = v.bits().unwrap();
        let ones: Vec<_> = bits
            .iter()
            .enumerate()
            .filter_map(|(i, &b)| (b == 1).then_some(i))
            .collect();
        assert_eq!(ones, [35, 36, 39, 40, 43, 44, 45, 46, 48]);
        assert!(Indices::recover(&half_rate::tone(1, 32).unwrap()).is_none());
        assert!(Indices { pitch: 120, ..v }.bits().is_none());
    }
    #[test]
    fn quantizers() {
        for b in 0..120 {
            assert_eq!(pitch_index(pitch_center(b).unwrap()), Some(b));
        }
        assert_eq!(pitch_index(f64::NAN), None);
        assert_eq!(gain(&[2.; 4], 1.), Some((2., 1.5)));
        assert_eq!(gain(&[0.], 0.), None);
    }
}
