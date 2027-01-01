//! Private receive-only trials. No changes to the baseline decoder.
mod carriers;
use super::*;
use std::cell::Cell;

const P25_PULSE: u16 = 705;

pub struct Receiver {
    baseline: Decoder,
    mask: u8,
    scale: f64,
    excitation: Excitation,
    envelope: u8,
    band_mode: u8,
    old_noise: [f32; 40],
    trial: u8,
    profile: u16,
    carriers: Option<Box<carriers::Carriers>>,
}
#[derive(Clone)]
pub(super) struct Excitation {
    phase: f64,
    hz: f64,
    harmonics: [f64; 56],
    tail: [f64; 80],
    state: u32,
}
impl Default for Excitation {
    fn default() -> Self {
        Self {
            phase: 0.,
            hz: 0.,
            harmonics: [0.; 56],
            tail: [0.; 80],
            state: 37,
        }
    }
}

// IDs isolated to receive-side parameter interpretation. The shared
// Indices parser and all previously available paths retain their old order.
const PARAMETER_TRIALS: [u8; 8] = [210, 219, 220, 223, 224, 225, 239, 246];

fn reorder_prba(mut v: Indices, swap_only: bool) -> Indices {
    // In the independent parser, raw positions 40..44 (zero-based) were
    // read as [A0, B2, B1, B0]. The observed ordering is [B2, B1, B0, A0].
    // Trial 219 swaps just the two LSBs as a negative control.
    let a = (v.prba13 & 1) as u8;
    v.prba13 = (v.prba13 & !1) | u16::from(v.prba47 & 1);
    v.prba47 = if swap_only {
        (v.prba47 & !1) | a
    } else {
        (v.prba47 & !7) | (a << 2) | ((v.prba47 & 7) >> 1)
    };
    v
}

const TRAJECTORY_TRIALS: [u16; 51] = [
    257, 261, 273, 285, 289, 297, 312, 314, 322, 323, 332, 333, 334, 335, 336, 337, 340, 348, 352,
    354, 356, 358, 374, 390, 402, 404, 407, 419, 427, 431, 440, 453, 461, 475, 485, 492, 565, 569,
    583, 620, 624, 634, 636, 639, 644, 645, 646, 651, 652, 653, 654,
];

impl Receiver {
    /// Extended receive-only trials. IDs through 255 retain their original
    /// meaning. Trajectory trials share the corrected interpretation of 210.
    pub fn candidate_ext(id: u16) -> Option<Self> {
        if id < 256 {
            return Self::candidate(id as u8);
        }
        if !TRAJECTORY_TRIALS.contains(&id) {
            return None;
        }
        let mut rx = Self::candidate(210)?;
        rx.profile = id;
        Some(rx)
    }
    /// Opt-in half-rate speech trials using the same public input encodings.
    pub fn candidate(id: u8) -> Option<Self> {
        let mixed = match id {
            id if carriers::epoch_trial(id) || carriers::spectral_trial(id) => 2,
            id if PARAMETER_TRIALS.contains(&id) => 2,
            1
            | 96
            | 100
            | 104
            | 109..=112
            | 115
            | 127
            | 129
            | 131
            | 141
            | 146
            | 153
            | 163
            | 171
            | 176
            | 178
            | 184
            | 186
            | 188
            | 192..=194
            | 200
            | 202
            | 216
            | 228
            | 230
            | 232
            | 233
            | 235..=238
            | 240
            | 245
            | 247..=254 => 2,
            116 | 117 | 135 | 140 | 150 | 156 | 165 | 166 | 173 | 180 | 187 | 190 => 2,
            68..=81
            | 60..=62
            | 65
            | 66
            | 82
            | 83
            | 93
            | 94
            | 97..=99
            | 102
            | 103
            | 217
            | 226
            | 227 => 2,
            2 | 8..=15 => 4,
            3 => 6,
            0..=55 | 67 | 87 => 0,
            _ => return None,
        };
        let mut rx = Self::new(1, 5.5)?;
        rx.trial = id;
        if id >= 16 {
            rx.carriers = Some(Box::default());
        }
        rx.baseline.mixed = mixed;
        rx.band_mode = if id == 4 { 1 } else { 0 };
        Some(rx)
    }

    /// One 72-bit DMR voice word in transmission order, with channel recovery.
    pub fn decode_dmr(&mut self, frame: &[u8; 9]) -> Samples {
        let indices = independent_speech::channel::Layout::rectangle(4, 18)
            .and_then(|layout| Indices::recover(&layout.untranspose(frame)));
        self.decode(indices)
    }
    /// Logical, unpacked AMBE+2 payload. A nonbinary element or a reserved
    /// speech pitch mutes the frame through the normal loss handler.
    pub fn decode49(&mut self, bits: &[u8; 49]) -> Samples {
        self.decode(Indices::from_bits(bits))
    }

    // Only mask 3 delegates BOTH voiced and unvoiced excitation to
    // Excitation. The generic renderer receives zero amplitudes every
    // frame, so none of its oscillator state contributes to the output.
    pub(super) fn fork_for_scoring(&self) -> Self {
        assert_eq!(
            (
                self.mask,
                self.baseline.mixed,
                self.envelope,
                self.band_mode
            ),
            (3, 0, 0, 0)
        );
        let mut copy = Self::new(3, self.baseline.output_db).unwrap();
        copy.excitation = self.excitation.clone();
        copy.baseline.history = self.baseline.history.clone();
        copy.baseline.lost = self.baseline.lost;
        copy
    }
    pub fn envelope(mask: u8, db: f64) -> Option<Self> {
        if mask > 15 {
            return None;
        }
        let mut rx = Self::new(1, db)?;
        rx.envelope = mask;
        Some(rx)
    }

    pub fn bands(id: u8, db: f64) -> Option<Self> {
        let mut rx = Self::combined(256, db)?;
        rx.band_mode = id;
        Some(rx)
    }
    pub fn combined(mask: u16, db: f64) -> Option<Self> {
        if mask > 511 {
            return None;
        }
        let mut rx = Self::new((mask >> 8) as u8, db)?;
        rx.baseline.mixed = mask as u8;
        Some(rx)
    }
    pub fn new(mask: u8, db: f64) -> Option<Self> {
        let mut baseline = Decoder::with_limiter();
        if mask > 7 || !baseline.set_output_db(db) {
            return None;
        }
        Some(Self {
            baseline,
            mask,
            scale: 10f64.powf(db / 20.) / 32768.,
            excitation: Excitation::default(),
            envelope: 0,
            band_mode: 0,
            old_noise: [0.; 40],
            trial: 0,
            profile: 0,
            carriers: None,
        })
    }
    pub fn decode(&mut self, v: Option<Indices>) -> Samples {
        if self.mask == 0 {
            return self.baseline.decode_or_mute(v);
        }
        let Some(v) = v.filter(|v| v.bits().is_some()) else {
            self.excitation = Excitation::default();
            self.old_noise.fill(0.);
            if let Some(c) = self.carriers.as_deref_mut() {
                *c = carriers::Carriers::default();
            }
            return self.baseline.decode_or_mute(None);
        };
        let mut v = v;
        let mut route = self.trial;
        if PARAMETER_TRIALS.contains(&route) {
            v = reorder_prba(v, route == 219);
            route = match route {
                225 => 241,
                239 => 242,
                246 => 244,
                223 | 224 => 223,
                _ => 199,
            };
        }
        let base = &mut self.baseline;
        base.lost = 0;
        // At three pitch cell boundaries the highest partial was absent
        // on repeated fully voiced diagnostic inputs. This alternative
        // retains the supported partition range 10..=56.
        if (matches!(self.trial, 220 | 224) || self.profile >= 419)
            && matches!(v.pitch, 17 | 65 | 102)
        {
            let (hz, n) = shape(v.pitch);
            let mut x = expand(v, n - 1);
            for (z, p) in x.iter_mut().zip(base.history.prediction_mode(hz, n - 1, 2)) {
                *z += p;
            }
            base.history.log = x;
            base.history.hz = hz;
            base.history.g = base.history.g * 0.5 + PROFILE[1][v.gain as usize];
        } else {
            base.history.update_mode(v, base.mixed);
        }
        let h = &base.history;
        let hz = h.hz;
        let scale = self.scale * h.g.exp2() / (h.log.len() as f64).sqrt();
        if let Some(c) = self.carriers.as_deref_mut() {
            c.profile = self.profile;
            return c.render(h, v, scale, route);
        }
        let mut m = Model {
            pitch_hz: Some(hz as f32),
            periodicity: 0.,
            voiced_power: 0.,
            rms: 0.,
            harmonics: [0.; 66],
            noise: [0.; 40],
        };
        let mut harmonics = [0.; 56];
        let mut noise = [0.; 240];
        let mut power = 0.;
        let mut weighted = 0.;
        let mixed = (base.mixed != 0).then(|| mixed::magnitudes(h, v, base.mixed));
        let mut amps = [0.; 56];
        for (i, &x) in h.log.iter().enumerate() {
            let f = hz * (i + 1) as f64;
            let gain = if self.mask & 4 != 0 {
                // Broad maximum in the consonant band, with a modest low shelf.
                0.88 + 0.43 / (1. + ((f - 2450.) / 1100.).powi(2))
            } else {
                1.
            };
            let a = mixed.as_ref().map_or_else(|| x.exp2(), |z| z[i]) * scale;
            amps[i] = a * gain;
            power += a * a;
            weighted += amps[i] * amps[i];
        }
        let adjust = (power / weighted.max(1e-30)).sqrt();
        for (i, &amp) in amps[..h.log.len()].iter().enumerate() {
            let f = hz * (i + 1) as f64;
            let mut a = amp * adjust;
            if (8..=13).contains(&self.trial) {
                let uv = !voiced(v.voicing as usize, f);
                let ratio = match self.trial {
                    8 if uv => 1.25,
                    9 if uv => 1. + 0.5 * ((f - 1000.) / 2000.).clamp(0., 1.),
                    10 => 0.92 + 0.35 * (f / 2600.).min(1.),
                    11 => 0.95 + 0.3 * (f / 2600.).min(1.),
                    12 if uv => 1. + 0.35 * ((f - 750.) / 1750.).clamp(0., 1.),
                    13 if uv => 0.85 + 0.70 * (f / 3000.).min(1.),
                    _ => 1.,
                };
                a *= ratio;
                if matches!(self.trial, 11 | 12) {
                    a *= (-0.05 * (h.log[i] - 2.8)).exp2();
                }
            }
            if self.trial == 5 {
                a *= (-0.1 * (h.log[i] - 2.)).exp2();
            }
            if self.trial == 6 && !voiced(v.voicing as usize, f) {
                a *= 0.7;
            }
            if self.envelope & 2 != 0 && !voiced(v.voicing as usize, f) {
                a *= 1. + 0.28 * ((f - 900.) / 1200.).clamp(0., 1.);
            }
            let j = bands::index(self.band_mode, f, hz);
            if voiced(v.voicing as usize, 500. * j as f64 + 250.) {
                if self.mask & 1 != 0 {
                    // Blend a fraction of upper voiced energy into the local noise band.
                    // Keep the pitch carrier coherent and preserve total modeled power.
                    if matches!(self.trial, 14 | 15) {
                        let spread = 0.25 * ((f - 850.) / 1400.).clamp(0., 1.);
                        let amp = a * (1. - 0.08 * ((f - 450.) / 800.).clamp(0., 1.));
                        mixed::spread(&mut m.noise, f, hz, (amp * spread.sqrt()) as f32);
                        harmonics[i] = amp * (1. - spread).sqrt();
                    } else {
                        harmonics[i] = a;
                    }
                } else {
                    m.harmonics[i] = a as f32;
                }
            } else if self.mask & 2 != 0 {
                self.excitation.band(&mut noise, f, hz, a);
            } else {
                if base.mixed & 4 != 0 {
                    mixed::spread(&mut m.noise, f, hz, a as f32);
                    continue;
                }
                let j = ((f / 100.) as usize).min(39);
                m.noise[j] = m.noise[j].hypot(a as f32);
            }
        }
        let old_harmonics = self.excitation.harmonics;
        let custom = if matches!(self.trial, 7 | 15) {
            self.excitation.mix_dstar(hz, &harmonics, &noise)
        } else {
            self.excitation.mix(hz, &harmonics, &noise)
        };
        if self.envelope != 0 {
            let cursor = Cell::new(0);
            let raw = std::cell::RefCell::new([0f32; 160]);
            base.synth.render_mapped(&m, |x| {
                let j = cursor.get();
                cursor.set(j + 1);
                raw.borrow_mut()[j] = x + custom[j] as f32;
                0.
            });
            let mut power = Trajectory::default();
            for (&a, &b) in old_harmonics.iter().zip(&harmonics) {
                power.voiced.add(a, b)
            }
            for (&a, &b) in self.old_noise.iter().zip(&m.noise) {
                power.noise.add(a.into(), b.into())
            }
            self.old_noise = m.noise;
            return power.render(raw.into_inner(), self.envelope);
        }
        let index = Cell::new(0);
        base.synth.render_mapped(&m, |x| {
            let j = index.get();
            index.set(j + 1);
            soft_peak(x + custom[j] as f32)
        })
    }
}

impl Excitation {
    pub(super) fn band(&mut self, noise: &mut [f64; 240], f: f64, width: f64, amp: f64) {
        let first = ((f - 0.5 * width) * 0.03).ceil().max(1.) as usize;
        let end = (((f + 0.5 * width) * 0.03).ceil() as usize).min(120);
        if first >= end {
            return;
        }
        let gain = amp / ((end - first) as f64).sqrt();
        for k in first..end {
            self.state = self.state.wrapping_mul(1664525).wrapping_add(1013904223);
            let angle = 2. * PI * self.state as f64 / 4294967296.;
            let (mut s, mut c) = angle.sin_cos();
            let (sn, cs) = (2. * PI * k as f64 / 240.).sin_cos();
            for z in noise.iter_mut() {
                *z += gain * s;
                (s, c) = (s * cs + c * sn, c * cs - s * sn);
            }
        }
    }
    pub(super) fn mix(&mut self, hz: f64, amps: &[f64; 56], noise: &[f64; 240]) -> [f64; 160] {
        self.mix_profile::<false, false>(hz, amps, noise, 0.)
    }
    pub(super) fn mix_dstar(
        &mut self,
        hz: f64,
        amps: &[f64; 56],
        noise: &[f64; 240],
    ) -> [f64; 160] {
        self.mix_profile::<true, false>(hz, amps, noise, 0.)
    }
    pub(super) fn mix_star_656(
        &mut self,
        hz: f64,
        amps: &[f64; 56],
        noise: &[f64; 240],
        native: f64,
    ) -> [f64; 160] {
        self.mix_profile::<true, true>(hz, amps, noise, native)
    }
    fn mix_profile<const DSTAR: bool, const SHORT_BLEND: bool>(
        &mut self,
        hz: f64,
        amps: &[f64; 56],
        noise: &[f64; 240],
        native: f64,
    ) -> [f64; 160] {
        let was_voiced = self.harmonics.iter().any(|&x| x != 0.);
        let now_voiced = amps.iter().any(|&x| x != 0.);
        let begin = if was_voiced { self.hz } else { hz };
        let end = if now_voiced { hz } else { begin };
        let mut out = [0.; 160];
        for (j, y) in out.iter_mut().enumerate() {
            let angle = PI * ((j as f64 + 0.5) / 160.).min(0.5);
            let (s, c) = angle.sin_cos();
            let mix = if SHORT_BLEND {
                let t = ((j as f64 + 0.5) / (110. - 15. * native)).min(1.);
                t + 0.5 * native * t * (1. - t) * (2. * t - 1.)
            } else if DSTAR {
                ((j as f64 + 0.5) / 120.).min(1.)
            } else {
                s * s
            };
            *y = noise[j];
            if j < 80 {
                *y = *y * s + self.tail[j] * c;
            }
            let pitch = begin + mix * (end - begin);
            for (i, (&a, &b)) in self.harmonics.iter().zip(amps).enumerate() {
                if a == 0. && b == 0. {
                    continue;
                }
                let k = (i + 1) as f64;
                let cutoff = ((4000. - pitch * k) / 120.).clamp(0., 1.);
                let phase = self.phase * k + ((i * i) % 67) as f64 * 2. * PI / 67.;
                let magnitude = a + (b - a) * mix;
                *y += cutoff * magnitude * phase.sin();
            }
            self.phase = (self.phase + 2. * PI * pitch / 8000.) % (2. * PI);
        }
        self.tail.copy_from_slice(&noise[160..]);
        self.harmonics = *amps;
        self.hz = hz;
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame(voicing: u8) -> Indices {
        Indices {
            pitch: 82,
            voicing,
            gain: 26,
            prba13: 48,
            prba47: 3,
            hoc: [7, 3, 4, 2],
        }
    }
    #[test]
    fn modes_and_mutes() {
        assert!(Receiver::new(8, 0.).is_none());
        assert!(Receiver::new(0, f64::NAN).is_none());
        let mut baseline = Decoder::with_limiter();
        baseline.set_output_db(5.5);
        for mask in 0..8 {
            let mut rx = Receiver::new(mask, 5.5).unwrap();
            let mut fresh = Receiver::new(mask, 5.5).unwrap();
            for i in [0, 14, 16, 3, 30, 8] {
                let y = rx.decode(Some(frame(i)));
                if mask == 0 {
                    assert_eq!(y, baseline.decode_or_mute(Some(frame(i))));
                }
                assert!(y.iter().any(|&s| s != 0));
                assert!(y.iter().all(|s| s.unsigned_abs() <= 32736));
            }
            for _ in 0..3 {
                assert_eq!(rx.decode(None), [0; 160]);
            }
            assert_eq!(rx.decode(Some(frame(0))), fresh.decode(Some(frame(0))));
        }
    }
    #[test]
    fn continuity() {
        let mut e = Excitation::default();
        let mut a = [0.; 56];
        a[0] = 1.;
        let first = e.mix(100., &a, &[0.; 240]);
        let second = e.mix(180., &a, &[0.; 240]);
        assert!((first[159] - second[0]).abs() < 0.08);
        let third = e.mix(180., &a, &[0.; 240]);
        assert!((second[159] - third[0]).abs() < 0.142);
    }
    #[test]
    fn noise_level() {
        for mask in [0, 2] {
            let mut rx = Receiver::new(mask, 0.).unwrap();
            let mut x = Vec::new();
            for _ in 0..100 {
                x.extend(rx.decode(Some(frame(16))).map(f64::from));
            }
            let energy = x.iter().map(|s| s * s).sum::<f64>();
            let rms = (energy / x.len() as f64).sqrt();
            let periodicity = ((20..=140)
                .map(|lag| {
                    (x.iter().zip(&x[lag..]).map(|(a, b)| a * b).sum::<f64>() / energy).powi(2)
                })
                .sum::<f64>()
                / 121.)
                .sqrt();
            eprintln!("mask {mask}: RMS {rms:.2}, lag correlation RMS {periodicity:.5}");
            assert!(rms > 10. && rms < 30000.);
        }
    }
}

#[derive(Default)]
struct Norms {
    left: f64,
    right: f64,
    cross: f64,
}
impl Norms {
    fn add(&mut self, a: f64, b: f64) {
        self.left += a * a;
        self.right += b * b;
        self.cross += a * b;
    }
    fn interpolated(&self, t: f64) -> f64 {
        self.left * (1. - t).powi(2) + self.right * t * t + 2. * self.cross * t * (1. - t)
    }
    fn ramp(&self, t: f64) -> f64 {
        self.left * (1. - t) + self.right * t
    }
}
#[derive(Default)]
struct Trajectory {
    voiced: Norms,
    noise: Norms,
}
impl Trajectory {
    fn render(&self, mut raw: [f32; 160], mask: u8) -> Samples {
        let mut target = 0.;
        let mut actual = 0.;
        let level_before = self.voiced.left + self.noise.left;
        let level_now = self.voiced.right + self.noise.right;
        let transient = ((level_now + 1e-10) / (level_before + 1e-10))
            .log2()
            .clamp(-3., 3.)
            / 3.;
        for (j, value) in raw.iter_mut().enumerate() {
            let tv = (PI * ((j as f64 + 0.5) / 160.).min(0.5)).sin().powi(2);
            let tn = ((j + 1) as f64 / 80.).min(1.);
            let base = self.voiced.interpolated(tv) + self.noise.interpolated(tn);
            let mut gain = 1.;
            if mask & 1 != 0 {
                let desired = self.voiced.ramp(tv) + self.noise.ramp(tn);
                gain = ((desired + 1e-12) / (base + 1e-12)).sqrt().clamp(1., 1.4);
            }
            if mask & 4 != 0 {
                gain *= 1. + 0.33 * transient * (PI * tn).sin().powi(2);
            }
            *value *= gain as f32;
            target += 0.5 * base * gain * gain;
            actual += f64::from(*value).powi(2);
        }
        let correction = if mask & 8 != 0 {
            ((target + 1e-10) / (actual + 1e-10))
                .powf(0.35)
                .clamp(0.82, 1.22)
        } else {
            1.
        };
        std::array::from_fn(|j| {
            let mix = (PI * (j as f64 + 0.5) / 160.).sin().powi(2);
            let gain = 1. + (correction - 1.) * mix;
            (soft_peak(raw[j] * gain as f32) * 32768.).round() as i16
        })
    }
}

#[cfg(test)]
mod envelope_tests {
    use super::*;
    fn frame(voicing: u8, gain: u8) -> Indices {
        Indices {
            pitch: 75,
            voicing,
            gain,
            prba13: 85,
            prba47: 9,
            hoc: [9, 3, 2, 1],
        }
    }
    #[test]
    fn modes() {
        assert!(Receiver::envelope(16, 0.).is_none());
        for mask in 0..16 {
            let mut rx = Receiver::envelope(mask, 5.5).unwrap();
            let mut original = Receiver::combined(256, 5.5).unwrap();
            for v in [frame(0, 27), frame(4, 31), frame(16, 26), frame(0, 18)] {
                let received = rx.decode(Some(v));
                if mask == 0 {
                    assert_eq!(received, original.decode(Some(v)));
                }
                assert!(received.iter().all(|x| x.unsigned_abs() <= 32736));
                assert!(received.iter().any(|&x| x != 0));
            }
            for _ in 0..3 {
                assert_eq!(rx.decode(None), [0; 160]);
            }
            assert_eq!(
                rx.decode(Some(frame(0, 20))),
                Receiver::envelope(mask, 5.5)
                    .unwrap()
                    .decode(Some(frame(0, 20)))
            );
        }
    }
    #[test]
    fn amplitude_ramp() {
        let mut t = Trajectory::default();
        t.voiced.add(0.2, 0.);
        t.voiced.add(0., 0.2);
        let raw = [0.1; 160];
        let base = t.render(raw, 0);
        let comp = t.render(raw, 1);
        assert!(comp[40] > base[40]);
        assert_eq!(comp[120], base[120]);
        let mut rise = Trajectory::default();
        rise.noise.add(0.01, 0.3);
        assert!(rise.render(raw, 4)[40] > base[40]);
        let mut steady = Trajectory::default();
        steady.noise.add(0.1, 0.1);
        assert_eq!(steady.render(raw, 1 | 4), base);
    }
    #[test]
    fn level_variation() {
        let mut spread = Vec::new();
        for mask in [0, 8] {
            let mut rx = Receiver::envelope(mask, 0.).unwrap();
            let mut levels = Vec::new();
            for i in 0..140 {
                let y = rx.decode(Some(frame(16, 24)));
                if i >= 40 {
                    let energy = y.iter().map(|&x| (x as f64).powi(2)).sum::<f64>() / 160.;
                    levels.push(10. * energy.log10());
                }
            }
            let m = mean(&levels);
            let sd =
                (levels.iter().map(|x| (x - m).powi(2)).sum::<f64>() / levels.len() as f64).sqrt();
            eprintln!("mask {mask}: constant noise index frame RMS deviation {sd:.4} dB");
            spread.push(sd);
        }
        assert!(spread[1] < spread[0]);
    }
}

#[cfg(test)]
mod wire_receive {
    use super::*;
    use independent_speech::channel::Layout;
    #[test]
    fn priority_field_order() {
        // All possible values of both PRBA groups, including high bits.
        for a in 0..512 {
            for b in 0..128 {
                let v = Indices {
                    pitch: 67,
                    voicing: 5,
                    gain: 18,
                    prba13: a,
                    prba47: b,
                    hoc: [17, 4, 3, 7],
                };
                let mut payload = v.bits().unwrap();
                payload[40..44].copy_from_slice(&[b >> 2 & 1, b >> 1 & 1, b & 1, (a & 1) as u8]);
                assert_eq!(
                    reorder_prba(Indices::from_bits(&payload).unwrap(), false),
                    v
                );
            }
        }
    }
    #[test]
    fn priority_audio() {
        for (old, new) in [(199, 210), (241, 225), (242, 239), (244, 246)] {
            let mut baseline = Receiver::candidate(old).unwrap();
            let mut rx = Receiver::candidate(new).unwrap();
            for p in 0..120 {
                let v = Indices {
                    pitch: p,
                    voicing: p % 32,
                    gain: 18,
                    prba13: 101 + p as u16,
                    prba47: p,
                    hoc: [14, 1, 12, 4],
                };
                let mut payload = v.bits().unwrap();
                payload[40..44].rotate_left(1);
                assert_eq!(baseline.decode(Some(v)), rx.decode49(&payload));
            }
            assert_eq!(rx.decode49(&[2; 49]), [0; 160]);
        }
    }
    #[test]
    fn raw_and_dmr_match() {
        let layout = Layout::rectangle(4, 18).unwrap();
        let mut raw = Receiver::new(3, 0.).unwrap();
        let mut dmr = Receiver::new(3, 0.).unwrap();
        let mut indices = Receiver::new(3, 0.).unwrap();
        for i in 0..120u8 {
            let value = Indices {
                pitch: i,
                voicing: i % 32,
                gain: 31 - i % 32,
                prba13: 4 * i as u16,
                prba47: i,
                hoc: [i % 32, i % 16, 15 - i % 16, i % 8],
            };
            let word = layout.transpose(&value.protect().unwrap());
            let bits = value.bits().unwrap();
            let pcm = indices.decode(Some(value));
            assert_eq!(raw.decode49(&bits), pcm);
            assert_eq!(dmr.decode_dmr(&word), pcm);
            assert!(pcm.iter().all(|s| s.unsigned_abs() <= 32736));
        }
        assert_eq!(raw.decode49(&[2; 49]), [0; 160]);
        assert_eq!(raw.decode49(&[1; 49]), [0; 160]);
    }
}

#[test]
fn candidate_equivalence() {
    let mut control = Receiver::new(1, 5.5).unwrap();
    let mut candidates: Vec<_> = (0..=55)
        .chain(PARAMETER_TRIALS)
        .chain(68..=81)
        .chain((0..=255).filter(|id| carriers::epoch_trial(*id)))
        .chain((0..=255).filter(|id| carriers::spectral_trial(*id)))
        .chain([
            116, 117, 135, 140, 150, 156, 165, 166, 173, 180, 187, 190, 60, 61, 62, 65, 66, 82, 83,
            93, 94, 97, 98, 99, 102, 103, 217, 226, 227, 67, 87, 96, 100, 104, 109, 110, 111, 163,
            171, 176, 178, 184, 186, 188, 216, 228, 230, 232, 233, 235, 236, 237, 238, 240, 245,
            247, 248, 249, 250, 251, 252, 253, 254, 112, 115, 127, 129, 131, 141, 146, 153, 192,
            193, 194, 200, 202,
        ])
        .map(|id| {
            (
                Receiver::candidate(id).unwrap(),
                Receiver::candidate(id).unwrap(),
            )
        })
        .collect();
    assert!(Receiver::candidate(206).is_none());
    assert!(Receiver::candidate(255).is_none());
    let layout = independent_speech::channel::Layout::rectangle(4, 18).unwrap();
    for i in 0u8..24 {
        let v = Indices {
            pitch: i * 5,
            voicing: i,
            gain: 27,
            prba13: 180,
            prba47: 78,
            hoc: [4, 2, 3, 5],
        };
        let bits = v.bits().unwrap();
        let word = layout.transpose(&v.protect().unwrap());
        let expected = control.decode49(&bits);
        for (id, (dmr, raw)) in candidates.iter_mut().enumerate() {
            let value = dmr.decode_dmr(&word);
            assert_eq!(value, raw.decode49(&bits));
            if id == 0 {
                assert_eq!(value, expected);
            }
            assert!(value.iter().all(|s| s.unsigned_abs() <= 32736));
        }
    }
}

#[test]
fn trajectory_wire_equivalence() {
    let layout = independent_speech::channel::Layout::rectangle(4, 18).unwrap();
    for id in 0..=255 {
        assert_eq!(
            Receiver::candidate_ext(id).is_some(),
            Receiver::candidate(id as u8).is_some()
        );
    }
    for id in [256, 324, u16::MAX] {
        assert!(Receiver::candidate_ext(id).is_none());
    }
    for id in TRAJECTORY_TRIALS {
        let mut rx = Receiver::candidate_ext(id).unwrap();
        let mut raw = Receiver::candidate_ext(id).unwrap();
        for p in 0..120 {
            let v = Indices {
                pitch: p,
                voicing: p % 32,
                gain: 31,
                prba13: 511,
                prba47: 127,
                hoc: [31, 15, 15, 7],
            };
            let word = layout.transpose(&v.protect().unwrap());
            let y = rx.decode_dmr(&word);
            assert_eq!(y, raw.decode49(&v.bits().unwrap()));
            assert!(y.iter().all(|s| s.unsigned_abs() <= 32736));
            if p == 55 {
                assert_eq!(rx.decode49(&[1; 49]), [0; 160]);
                assert_eq!(raw.decode49(&[2; 49]), [0; 160]);
            }
        }
    }
}

#[cfg(feature = "dstar-658")]
#[derive(Default)]
pub(super) struct StarVoice(carriers::Carriers);

#[cfg(feature = "dstar-658")]
impl StarVoice {
    pub(super) fn render(
        &mut self,
        hz: f64,
        voiced: [f64; 56],
        shape: &[f64],
        noise: &[f32; 40],
    ) -> Samples {
        self.0.profile = if cfg!(feature = "dstar-661") { 661 } else { 654 };
        let mut angles = carriers::tract(shape);
        // Let lower harmonics follow the vocal tract more closely for deep
        // voices. Keep the 658 pulse timing and upper partials intact.
        if cfg!(feature = "dstar-659") {
            for (i, angle) in angles.iter_mut().enumerate() {
                let f = (i + 1) as f64 * hz;
                *angle *= 1.
                    + 0.23 * ((140. - hz) / 30.).clamp(0., 1.) * ((1600. - f) / 550.).clamp(0., 1.);
                if cfg!(feature = "dstar-660") {
                    // Concentrate the lower harmonics within each pulse
                    // without shifting the fundamental frequency.
                    let deep = ((165. - hz) / 55.).clamp(0., 1.);
                    *angle += 0.88 * deep * (f / 200.).atan();
                }
            }
        }
        self.0.excitation(241, hz, voiced, angles, [0.; 280], noise)
    }
}

#[cfg(feature = "p25-rust")]
#[derive(Default)]
pub(super) struct FullRateVoice(carriers::Carriers);

#[cfg(feature = "p25-rust")]
impl FullRateVoice {
    pub(super) fn render(
        &mut self,
        hz: f64,
        voiced: [f64; 56],
        shape: &[f64],
        noise: &[f32; 40],
    ) -> Samples {
        // Offset part of the vocal tract phase to concentrate each pulse.
        self.0.profile = P25_PULSE;
        let mut phase = carriers::tract(shape);
        for angle in &mut phase {
            *angle *= -0.24;
        }
        self.0.excitation(241, hz, voiced, phase, [0.; 280], noise)
    }
}
