//! Local D-STAR speech receive experiment based on synthetic acoustic fits.
use super::*;
use dstar_tx::{OFF, RESPONSE};
use independent_speech::dstar;
use receive::Excitation;

struct Speech {
    pitch: usize,
    gain: usize,
    mask: usize,
    ids: [usize; 6],
}
impl Speech {
    fn parse(frame: &[u8; 9]) -> Option<Self> {
        let recovered = dstar::recover(frame)?;
        let bits = recovered.bits;
        if recovered.distances.iter().sum::<u32>() >= 6 || bits.iter().any(|&b| b > 1) {
            return None;
        }
        let value = |idx: &[usize]| idx.iter().fold(0, |v, &i| 2 * v + usize::from(bits[i]));
        let pitch = value(&[0, 1, 2, 3, 4, 5, 47]);
        let gain = value(&[6, 7, 8, 9, 41, 42]);
        let mask = value(&[37, 38, 39, 40]);
        let ids = [
            value(&[10, 11, 12, 13, 14, 15, 16, 43, 44]),
            value(&[17, 18, 19, 20, 21, 45, 46]),
            value(&[22, 23, 24, 25]),
            value(&[26, 27, 28, 29]),
            value(&[30, 31, 32, 33]),
            value(&[34, 35, 36]),
        ];
        if pitch > 123
            || gain > 63
            || mask > 15
            || ids
                .iter()
                .enumerate()
                .any(|(j, &i)| i >= OFF[j + 1] - OFF[j])
        {
            return None;
        }
        Some(Self {
            pitch,
            gain,
            mask,
            ids,
        })
    }
    fn residual(&self, n: usize) -> Option<Vector> {
        let basis = experimental::BASES.get(n.checked_sub(10)?)?;
        let mut out = vec![0.; n];
        let mut components = basis.iter();
        for (j, &id) in self.ids.iter().enumerate() {
            let response = RESPONSE.get(OFF[j] + id)?;
            for &v in response {
                for (sample, &weight) in out.iter_mut().zip(components.next()?) {
                    *sample += v * weight;
                }
            }
        }
        Some(out)
    }
}
pub struct Receiver {
    prev: Vector,
    excitation: Excitation,
    lost: u8,
    mode: u8,

    gain_db: f64,
    trial: u8,
    evidence: f64,
    trim: f64,
}
impl Default for Receiver {
    fn default() -> Self {
        Self {
            prev: vec![],
            excitation: Excitation::default(),
            lost: 0,
            mode: 193,

            gain_db: -0.8,
            trial: 0,
            evidence: 0.,
            trim: 0.,
        }
    }
}
impl Receiver {
    /// Opt-in receive experiments. ID zero preserves the existing receiver.
    pub fn candidate(id: u8) -> Option<Self> {
        (id <= 7).then(|| Self {
            trial: id,
            ..Self::default()
        })
    }

    pub fn new(mode: u8, gain_db: f64) -> Option<Self> {
        if !matches!(mode, 129 | 193) || !(-60.0..=36.).contains(&gain_db) {
            return None;
        }
        Some(Self {
            mode,
            gain_db,
            ..Self::default()
        })
    }
    pub fn decode(&mut self, frame: &[u8; 9]) -> Samples {
        if let Some(samples) = Speech::parse(frame).and_then(|s| self.render(s)) {
            self.lost = 0;
            return samples;
        }
        self.lost = self.lost.saturating_add(1);
        self.excitation = Excitation::default();
        if self.lost >= 3 {
            self.prev.clear();
        }
        [0; 160]
    }
    fn render(&mut self, fields: Speech) -> Option<Samples> {
        // Native unvoiced speech repeatedly uses the 100 Hz analysis grid.
        // Integrate evidence from aperiodic frames only; never change trim
        // abruptly at a pitch transition.
        if self.trial != 0 {
            if fields.mask == 0 {
                let native = if fields.pitch == 95 { 1. } else { 0. };
                self.evidence += 0.28 * (native - self.evidence);
            }
            let target = ((self.evidence - 0.28) / 0.42).clamp(0., 1.) * 3.8;
            self.trim += 0.23 * (target - self.trim);
        }
        let hz = 417.89 * (-0.015086 * fields.pitch as f64).exp();
        let n = ((3701.6 / hz).floor() as usize).clamp(10, 56);
        let mut shape = fields.residual(n)?;
        if !self.prev.is_empty() {
            let count = self.prev.len();
            for (i, value) in shape.iter_mut().enumerate() {
                let j = (((i + 1) * count) as f64 / n as f64 - 1.).clamp(0., (count - 1) as f64);
                let prior = self.prev[j as usize] * (1. - j.fract())
                    + self.prev[j.ceil() as usize] * j.fract();
                let rho = match self.trial {
                    2 => 0.77,
                    3 => 0.82,
                    _ => 0.8,
                };
                *value += rho * prior;
            }
        }
        center(&mut shape);
        // The uppermost harmonic is outside the useful measurement band.
        // Limit its contribution when the harmonic grid changes next frame.
        let end = n - 1;
        shape[end] = shape[end].min(mean(&shape[n * 3 / 5..n * 4 / 5]) + 1.5);
        if shape.iter().any(|v| !v.is_finite()) {
            return None;
        }
        for x in &mut shape {
            *x = x.clamp(-12., 12.);
        }
        let z = fields.gain as f64 - 46.;
        let gain = 8.85 + 0.15 * z + 0.006 * (z - 8.).max(0.).powi(2);
        let adjust = match self.trial {
            2 => 1.5,
            3 => -1.5,
            4 => 1.1,
            5 => -1.1,
            _ => 0.,
        };
        let scale = 10f64.powf((self.gain_db + self.trim + adjust) / 20.) * gain.exp2()
            / ((n as f64).sqrt() * 32768.);
        let mut noise = [0.; 240];
        let mut voiced = [0.; 56];
        let contrast = match self.trial {
            4 => 0.855,
            5 => 0.945,
            _ => 0.9,
        };
        for (i, &v) in shape.iter().enumerate() {
            let f = (i + 1) as f64 * hz;
            let band = ((f / 1000.) as usize).min(3);
            let cutoff = if i + 1 == n {
                0.
            } else {
                ((3550. - f) / 130.).clamp(0., 1.)
            };
            let v = if f >= 2850. {
                let reference = &shape[n * 3 / 5..n * 4 / 5];
                v.min(mean(reference) + 1.6)
            } else {
                v
            };
            let amplitude = scale * cutoff * (contrast * v).exp2();
            if fields.mask & (8 >> band) != 0 {
                voiced[i] = amplitude;
            } else {
                self.excitation.band(
                    &mut noise,
                    f,
                    hz,
                    amplitude
                        * if self.trial == 6 {
                            0.52
                        } else if self.mode == 193 {
                            0.75
                        } else {
                            1.
                        },
                );
            }
        }
        self.prev = shape;
        let output = if self.trial == 7 {
            self.excitation.mix(hz, &voiced, &noise)
        } else {
            self.excitation.mix_dstar(hz, &voiced, &noise)
        };
        Some(output.map(|y| (soft_peak(y as f32) * 32768.).round() as i16))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use independent_speech::unpack;
    fn payload(data: [u8; 6]) -> [u8; 9] {
        dstar::encode(&unpack::<48>(&data).unwrap()).unwrap()
    }
    #[test]
    fn malformed_and_special_frames() {
        let mut rx = Receiver::default();
        assert_eq!(rx.decode(&dstar::NO_SOUND), [0; 160]);
        for p in 124..128u8 {
            let f = payload([(p >> 1) << 2, 0, 0, 0, 0, p & 1]);
            assert_eq!(rx.decode(&f), [0; 160]);
        }
        assert!(Receiver::new(0, f64::NAN).is_none());
        assert!(Receiver::new(0, f64::INFINITY).is_none());
        let word = payload([0x8f, 0xff, 0xff, 0xff, 0xff, 0xff]);
        let sound = rx.decode(&word);
        assert!(sound.iter().any(|s| *s != 0));
        for _ in 0..3 {
            assert_eq!(rx.decode(&dstar::NO_SOUND), [0; 160]);
        }
        assert_eq!(rx.decode(&word), sound);
    }
    #[test]
    fn all_pitches_and_data_boundaries() {
        let mut rx = Receiver::default();
        let mut state = 0x7293f512u32;
        for p in 0..128u8 {
            for byte in [0, 255, 0xaa, 0x55] {
                let mut b = [byte; 6];
                b[0] = (p >> 1) << 2 | byte & 3;
                b[5] = (byte & 254) | (p & 1);
                let pcm = rx.decode(&payload(b));
                assert!(pcm.iter().all(|v| v.unsigned_abs() <= 32736));
            }
            for _ in 0..4 {
                let data = std::array::from_fn(|_| {
                    state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                    (state >> 24) as u8
                });
                assert!(rx.decode(&data).iter().all(|v| v.unsigned_abs() <= 32736));
            }
        }
    }
}

#[test]
fn candidate_levels() {
    let mut base = Receiver::default();
    let mut zero = Receiver::candidate(0).unwrap();
    let mut trial = Receiver::candidate(1).unwrap();
    assert!(Receiver::candidate(8).is_none());
    for i in 0..32 {
        let p = if i < 12 { 34u8 } else { 95 };
        let frame = dstar::encode(
            &independent_speech::unpack::<48>(&[(p >> 1) << 2 | 2, 0xc0, 0x45, 0x74, 0x20, p & 1])
                .unwrap(),
        )
        .unwrap();
        let a = base.decode(&frame);
        assert_eq!(a, zero.decode(&frame));
        let b = trial.decode(&frame);
        if i < 12 {
            assert_eq!(a, b);
        }
        assert!(b.iter().all(|s| s.unsigned_abs() <= 32736));
    }
    assert!(trial.trim > 3.6 && trial.trim < 3.81);
}
