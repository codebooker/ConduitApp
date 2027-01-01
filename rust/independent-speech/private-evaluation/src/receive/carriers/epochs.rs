//! Pitch-synchronous mixed excitation. The source changes at pulse boundaries,
//! independently of when a packet arrives.
use super::*;
mod pulse;
mod source_filter;

// Experiment groups of eight use the same on-wire model.
// 0–7 pulse evolution only. 8–15 filtered diffuse noise.
// 16–31 shared motion with different frequency dependence.
// 32–47 variable pressure and packet excitation. 48–55 band splits.
pub(super) fn timing(kind: usize) -> bool {
    matches!(kind, 198 | 234 | 241 | 242 | 244)
}
pub(super) fn clarity(kind: usize) -> bool {
    matches!(kind, 197 | 209 | 222 | 229 | 231 | 243)
}
pub(super) fn index(id: u8) -> Option<usize> {
    if timing(usize::from(id)) || clarity(usize::from(id)) {
        return Some(usize::from(id));
    }
    // Preserve the original positional indices. New variants keep their
    // external IDs so their filter and phase choices can be read directly.
    if matches!(
        id,
        195 | 196 | 199 | 201 | 207 | 208 | 211..=214 | 218 | 221
    ) {
        return Some(usize::from(id));
    }
    [
        132, 133, 134, 136, 137, 138, 139, 142, 143, 144, 145, 147, 148, 149, 151, 152, 154, 155,
        157, 158, 159, 160, 161, 162, 164, 167, 168, 169, 170, 172, 174, 175, 56, 57, 58, 59, 63,
        64, 95, 101, 105, 106, 107, 108, 113, 114, 128, 130, 177, 179, 181, 182, 183, 185, 189,
        191,
    ]
    .iter()
    .position(|x| *x == id)
}
pub(super) struct Epochs {
    pulse: Option<Box<pulse::Pulse>>,
    tract: Option<Box<source_filter::Tract>>,
    cycle: f64,
    seed: u32,
    pressure: f64,
    period: f64,
    left: [f64; 56],
    right: [f64; 56],
    angles: [f64; 56],
    filter: [f64; 81],
    past: [f64; 80],
    white_seed: u32,
    hp: [f64; 2],
    breath: [f64; 2],
    shelf: [f64; 2],
    deep_voice: f64,
    shelf_mix: f64,
    prior: [f64; 10],
}
impl Default for Epochs {
    fn default() -> Self {
        Self {
            tract: None,
            pulse: None,
            cycle: 1.,
            seed: 26893,
            pressure: 1.,
            period: 1.,
            left: [0.; 56],
            right: [0.; 56],
            angles: [0.; 56],
            filter: [0.; 81],
            past: [0.; 80],
            white_seed: 984793,
            hp: [0.; 2],
            breath: [0.; 2],
            shelf: [0.; 2],
            deep_voice: 0.,
            shelf_mix: 0.,
            prior: [0.; 10],
        }
    }
}
impl Epochs {
    // Normalize the amplitude of each half-bin frequency while keeping
    // its phase. The overlap includes history, but only current samples
    // can be updated. No decoded audio or additional packets are needed.
    fn flatten(white: &mut [f64; 240], start: usize) {
        static BASIS: std::sync::LazyLock<Vec<([f64; 80], [f64; 80])>> =
            std::sync::LazyLock::new(|| {
                (0..40)
                    .map(|k| {
                        let (ds, dc) = (TAU * (k as f64 + 0.5) / 80.).sin_cos();
                        let (mut s, mut c) = (0., 1.);
                        let mut row = ([0.; 80], [0.; 80]);
                        for i in 0..80 {
                            row.0[i] = c;
                            row.1[i] = s;
                            (s, c) = (s * dc + c * ds, c * dc - s * ds);
                        }
                        row
                    })
                    .collect()
            });
        let mut d = [0.; 80];
        let scale = 2. / 80f64.sqrt();
        for (c, s) in BASIS.iter() {
            let (mut a, mut b) = (0., 0.);
            for (j, &x) in white[start..start + 80].iter().enumerate() {
                a += x * c[j];
                b += x * s[j];
            }
            let norm = scale / (a * a + b * b + 1e-14).sqrt();
            for j in 0..80 {
                d[j] += (a * norm) * c[j] + (b * norm) * s[j];
            }
        }
        for j in start.max(80)..start + 80 {
            white[j] += d[j - start] - white[j];
        }
    }

    // Two-pole Butterworth, transposed direct form II. Filtering the noise
    // branch leaves the pitch pulse and low voiced harmonics intact.
    fn highpass(hp: &mut [f64; 2], freq: f64, x: &mut [f64]) {
        let k = (PI * freq / 8000.).tan();
        let norm = 1. / (1. + 2f64.sqrt() * k + k * k);
        let a1 = 2. * (k * k - 1.) * norm;
        let a2 = (1. - 2f64.sqrt() * k + k * k) * norm;
        for v in x {
            let u = *v * norm;
            let y = u + hp[0];
            hp[0] = hp[1] - 2. * u - a1 * y;
            hp[1] = u - a2 * y;
            *v = y;
        }
    }

    // The current endpoint becomes the next pulse's starting phase.
    // The common movement shifts the whole pulse. Independent motion
    // lets its shape evolve, with more freedom in upper harmonics.
    fn pulse(&mut self, kind: usize, hz: f64) {
        self.cycle -= 1.;
        self.left = self.right;
        let strength = if kind >= 32 {
            0.14
        } else if kind >= 16 {
            0.13
        } else {
            [0.08, 0.16, 0.25, 0.37][kind % 4]
        };
        let common = if kind >= 48 {
            (2. * rand_unit(&mut self.seed) - 1.) * if kind % 2 == 0 { 0.19 } else { 0.34 }
        } else if kind >= 32 {
            (rand_unit(&mut self.seed) * 2. - 1.) * [0.22, 0.34, 0.44, 0.55][kind % 4]
        } else if kind >= 16 {
            (2. * rand_unit(&mut self.seed) - 1.) * [0.18, 0.28, 0.38, 0.48][kind % 4]
        } else {
            0.
        };
        self.pressure = 1.
            + (rand_unit(&mut self.seed) - 0.5)
                * if kind >= 48 {
                    0.22
                } else if kind >= 32 {
                    0.52
                } else {
                    0.08
                };
        self.period = 1. + (rand_unit(&mut self.seed) - 0.5) * 0.012;
        for i in 0..56 {
            let f = hz * (i + 1) as f64;
            let d =
                (rand_unit(&mut self.seed) * 2. - 1.) * strength * (0.55 + 0.00043 * f.min(3400.));
            let slope = match kind {
                32.. => 1.,
                16..=19 => 1.,
                20..=23 => (i + 1) as f64 * 0.27,
                24..=27 => 0.55 + 0.7 * (f / 1300.).min(1.),
                28..=31 => 0.8 + 0.2 * (f / 1200.).min(1.),
                _ => 0.,
            };
            self.right[i] = wrap(self.left[i] + d + common * slope);
        }
    }
    // Fraction of diffuse power assigned to the filtered branch.
    pub(super) fn fraction(kind: usize, b: usize) -> f32 {
        let center = match kind {
            48 | 49 => 24.,
            50 | 51 => 18.,
            52 | 53 => 0.,
            _ => 12.,
        };
        ((b as f32 - center + 4.) / 8.).clamp(0., 1.)
    }
    fn unvoiced(&mut self, kind: usize, power: &[f32; 40], out: &mut [f64; 280]) {
        self.unvoiced_profile(kind, power, out, 0, 0.);
    }
    fn unvoiced_profile(
        &mut self,
        kind: usize,
        power: &[f32; 40],
        out: &mut [f64; 280],
        profile: u16,
        depth: f64,
    ) {
        // A fresh white sequence is filtered continuously by the old and new
        // impulse responses. The two branches share the same history.
        let variant = kind;
        let kind = if timing(kind) { 199 } else { kind };
        let mut taps = [0.; 81];
        for (j, tap) in taps.iter_mut().enumerate() {
            let x = PI * (j as f64 - 40.) / 40.;
            for (b, &a) in power.iter().enumerate() {
                *tap += f64::from(a) * ((b as f64 + 0.5) * x).cos();
            }
            *tap *= match kind {
                // A lighter taper retains narrower peaks in breath and fricatives.
                195..=208 if profile == 651 => 1. - 0.12 * (1. - x.cos()),
                195..=208 => 0.8 + 0.2 * x.cos(),
                _ => 0.54 + 0.46 * x.cos(),
            };
        }
        let target = power.iter().map(|&x| f64::from(x).powi(2)).sum::<f64>() * 0.5;
        let norm = (target / (taps.iter().map(|x| x * x).sum::<f64>() + 1e-16)).sqrt();
        for t in &mut taps {
            *t *= norm;
        }
        // The excitation is independent of the incoming packet timeline.
        // Only generated noise samples are retained between packets.
        let mut white = [0.; 240];
        white[..80].copy_from_slice(&self.past);
        if kind >= 32 {
            // Mode 634 draws one 20 ms excitation block before whitening.
            let length = match kind {
                _ if profile == 634 => 160,
                195 | 199 | 207 | 211 | 213 | 218 => 80,
                44.. => 160,
                _ => 80,
            };
            for chunk in white[80..].chunks_mut(length) {
                for i in 0..length / 2 {
                    let (mut s, mut c) = (TAU * rand_unit(&mut self.white_seed)).sin_cos();
                    let (ds, dc) = (TAU * (i as f64 + 0.5) / length as f64).sin_cos();
                    for value in chunk.iter_mut() {
                        *value += s * 2. / (length as f64).sqrt();
                        (s, c) = (s * dc + c * ds, c * dc - s * ds);
                    }
                }
            }
        } else {
            for x in &mut white[80..] {
                *x = (rand_unit(&mut self.white_seed) - 0.5) * 12f64.sqrt();
            }
        }
        if timing(variant) {
            for n in 0..3 {
                if n > 0 {
                    for start in [80, 160] {
                        Self::flatten(&mut white, start);
                    }
                }
                for start in [60, 140, 40, 120] {
                    Self::flatten(&mut white, start);
                }
            }
        }
        for j in 0..160 {
            let t = ((j as f64 + 0.5) / 112.).min(1.);
            // Ease the final part of the noise-filter blend while keeping
            // the midpoint close to the original transition.
            let t = if matches!(profile, 620 | 644) {
                let (length, skew) = if profile == 644 {
                    (125., 0.4)
                } else {
                    (132., 0.46)
                };
                let z = ((j as f64 + 0.5) / length).min(1.);
                z * (1. + skew) / (1. + skew * z)
            } else if matches!(variant, 234 | 242) || matches!(kind, 213 | 214) {
                t * t * (3. - 2. * t)
            } else {
                t
            };
            // Steepen the filter transition without shifting its midpoint.
            let t = t + depth * 0.65 * t * (1. - t) * (2. * t - 1.);
            out[j] = 0.;
            for k in 0..81 {
                out[j] += white[j + k] * (self.filter[k] * (1. - t) + t * taps[k]);
            }
        }
        self.filter = taps;
        self.past.copy_from_slice(&white[160..]);
    }
}
impl Carriers {
    // Boost sharp increases and attenuate abrupt declines in the decoded
    // envelope, with bounded changes per 400 Hz band. History is unaffected
    // by synthesis gains.
    pub(super) fn edge(&mut self, h: &History, id: usize) -> [f64; 10] {
        let state = self.epochs.get_or_insert_with(|| Box::default());
        let mut current = [0.; 10];
        for (i, &x) in h.log.iter().enumerate() {
            let b = ((i + 1) as f64 * h.hz / 400.) as usize;
            current[b.min(9)] += (x * 2.).exp2();
        }
        let old = state.prior;
        state.prior = current;
        std::array::from_fn(|i| {
            if old[i] <= 0. || current[i] <= 0. {
                return 1.;
            }
            let delta = 10. * (current[i] / old[i]).log10();
            let amount = match id {
                198 => 0.07 * delta,
                234 => 0.21 * (delta * if i <= 1 || i >= 5 { 0.42 } else { 1. }),
                _ => 0.12 * delta.signum() * (delta.abs() - 4.).max(0.),
            };
            10f64.powf(amount.clamp(-2.5, 2.5) / 20.)
        })
    }

    // Each harmonic starts at its preceding endpoint. Integrate a linear
    // pitch ramp, with a smooth move toward the new tract phase. Only
    // attacks, releases and jumps larger than half an octave use separate
    // old and new sinusoidal branches. There is no packet lookahead.
    fn trajectory(
        &mut self,
        hz: f64,
        amp: [f64; 56],
        angles: [f64; 56],
        bands: &[f32; 40],
    ) -> Samples {
        let profile = self.profile;
        let state = self.epochs.get_or_insert_with(|| Box::default());
        let mut noise = [0.; 280];
        state.unvoiced(241, bands, &mut noise);
        let mut out = std::array::from_fn(|i| if profile < 288 { noise[i] } else { 0. });
        let old = if self.hz == 0. { hz } else { self.hz };
        let dt = TAU / 8000.;
        let end = wrap(self.phase + dt * (56. * old + 104. * hz));
        let alpha = match profile {
            257 => 0.52,
            261 => 0.8,
            _ => 0.64,
        };
        let pitched = if profile >= 332 {
            ((hz - 112.) / 105.).clamp(0., 1.)
        } else {
            1.
        };
        let pulse = if profile >= 322 { 0.92 } else { 1.57 } + 0.22 * self.phase.sin();
        let strength = match profile {
            285 => 1.4,
            289 | 297 => 1.15,
            312 | 322 => 0.5,
            314 | 323 | 333 | 335 | 337 => 1.1,
            332 | 334 | 336 => 0.5,
            _ => 0.,
        };
        for i in 0..56 {
            let a = self.amp[i];
            let b = amp[i];
            let k = (i + 1) as f64;
            if a == 0. && b == 0. {
                continue;
            }
            if a == 0. {
                let random = TAU * rand_unit(&mut state.seed);
                self.scatter[i] = match profile {
                    297 => PI * (0.5 + 0.07 * k * k) + 0.16 * (random - PI),
                    312.. => pulse + 0.033 * k * k + wrap(random) * (0.16 + 0.7 * (1. - pitched)),
                    _ => random,
                };
            }
            let phi0 = wrap(k * self.phase + self.scatter[i] + alpha * state.angles[i]);
            let delta = if profile >= 272 {
                let change = (((hz / old).log2().abs() * 8.).min(1.)
                    + ((b - a) / (b + a + 1e-9)).abs())
                .min(1.);
                let wave = (self.phase * 1.28 + state.cycle).sin();
                strength * change * (wave + (rand_unit(&mut state.seed) - 0.5) * 0.5)
            } else {
                0.
            };
            // Partial attraction toward a curved pulse template balances
            // movement from changing magnitudes against a stable timbre.
            let delta = if profile >= 312 {
                delta + (0.18 * pitched) * wrap(pulse + 0.033 * k * k - self.scatter[i])
            } else {
                delta
            };
            self.scatter[i] = wrap(self.scatter[i] + delta);
            let phi1 = wrap(k * end + self.scatter[i] + alpha * angles[i]);
            let dphi = wrap(alpha * (angles[i] - state.angles[i]) + delta);
            let large = (hz / old).log2().abs() > 0.5;
            for (j, v) in out.iter_mut().enumerate() {
                let x = j as f64;
                let t = (x / 112.).min(1.);
                let r = t * t * (3. - 2. * t);
                if a == 0. || b == 0. || large {
                    *v += a * (1. - r).powf(0.7) * (phi0 + k * dt * old * x).cos()
                        + b * r.powf(0.7) * (phi1 + k * dt * hz * (x - 160.)).cos();
                } else {
                    let integral = if x < 112. {
                        x * (old + (hz - old) * 0.5 * t)
                    } else {
                        56. * (old - hz) + x * hz
                    };
                    *v += (a + (b - a) * t) * (phi0 + k * dt * integral + r * dphi).cos();
                }
            }
        }
        if profile >= 288 {
            // Two nonlinear controls use a bounded, polarity-symmetric
            // change in gain on voiced samples before adding diffuse noise.
            let old_energy = self.amp.iter().map(|x| x * x).sum::<f64>() * 0.5;
            let new_energy = amp.iter().map(|x| x * x).sum::<f64>() * 0.5;
            let q = if profile < 312 { 0.115 } else { 0. };
            for (j, v) in out.iter_mut().enumerate() {
                let t = (j as f64 / 112.).min(1.);
                let power = old_energy * (1. - t) + new_energy * t + 1e-10;
                let u = *v * *v / power;
                let weight = 1. + q * (u.min(9.) - 2.3) / (1. + 0.08 * u);
                *v = *v * weight + noise[j];
            }
            Epochs::highpass(
                &mut state.hp,
                if profile >= 304 { 144. } else { 154. },
                &mut out,
            );
        }
        if profile >= 272 {
            state.cycle = TAU * rand_unit(&mut state.seed);
        }
        self.phase = end;
        self.amp = amp;
        self.hz = hz;
        state.angles = angles;
        self.contour.apply(&mut out, 96);
        out.map(|y| (soft_peak(y as f32) * 32768.).round() as i16)
    }

    pub(in crate::receive) fn excitation(
        &mut self,
        kind: usize,
        hz: f64,
        amp: [f64; 56],
        angles: [f64; 56],
        mut noise: [f64; 280],
        bands: &[f32; 40],
    ) -> Samples {
        // Keep the 651 pulse and filter timing for the later texture trials.
        let profile = match self.profile {
            652..=654 | 661 | P25_PULSE => 651,
            other => other,
        };
        if profile >= 340 {
            let state = self.epochs.get_or_insert_with(|| Box::default());
            // Track sustained low voicing across consonants. No pitch
            // changes or additional frames are needed for the noise envelope.
            let depth = if matches!(self.profile, 654 | 661 | P25_PULSE) {
                if amp[0] > 0. {
                    let low = ((160. - hz) / 40.).clamp(0., 1.);
                    state.deep_voice += 0.045 * (low - state.deep_voice);
                }
                ((state.deep_voice - 0.52) / 0.22).clamp(0., 1.)
            } else {
                0.
            };
            state.unvoiced_profile(241, bands, &mut noise, profile, depth);
            if profile >= 427 {
                // Keep the fundamental intact while removing low-frequency noise.
                Epochs::highpass(&mut state.breath, 155., &mut noise[..160]);
            }
            if depth > 0. {
                // Restore short bursts in breath and fricatives by comparing
                // 6 ms and 15 ms energy windows within the current frame.
                // Taper to unity at both boundaries to avoid a 50 Hz step.
                let mut energy = [0.; 161];
                for i in 0..160 {
                    energy[i + 1] = energy[i] + noise[i] * noise[i];
                }
                for (i, x) in noise[..160].iter_mut().enumerate() {
                    let level = |radius: usize| {
                        let a = i.saturating_sub(radius);
                        let b = (i + radius + 1).min(160);
                        (energy[b] - energy[a]) / (b - a) as f64
                    };
                    let short = level(24);
                    let long = level(60);
                    let contrast = (short - long) / (short + long + 1e-14);
                    let edge = (i.min(159 - i) as f64 / 16.).min(1.);
                    *x *= 1. + 0.24 * depth * edge * (contrast - 0.06);
                }
            }
            let mut out = if profile >= 348 {
                state.pulse.get_or_insert_with(|| Box::default()).render(
                    // Isolate the output filter trial from later pulse experiments.
                    if profile == 645 { 583 } else { profile },
                    self.profile,
                    hz,
                    self.hz,
                    &amp,
                    &angles,
                    &noise,
                )
            } else {
                state
                    .tract
                    .get_or_insert_with(|| Box::default())
                    .render(hz, &amp, &noise)
            };
            Epochs::highpass(
                &mut state.hp,
                match profile {
                    // Breath noise is already filtered separately at 155 Hz.
                    // Preserve more of the fundamental in lower voices.
                    645 => 90.,
                    646 => 115.,
                    651 => 100.,
                    356.. => 145.,
                    _ => 114.,
                },
                &mut out,
            );
            if profile >= 374 {
                // Ease back the treble lift for sustained low P25 voices.
                // Ramp over this frame to avoid a step at the packet boundary.
                let next = if self.profile == P25_PULSE {
                    ((state.deep_voice - 0.25) / 0.30).clamp(0., 1.)
                } else {
                    0.
                };
                let prev = std::mem::replace(&mut state.shelf_mix, next);
                // High shelf fitted at 8 kHz for +0.99 dB at 2300 Hz and
                // +2.67 dB at 3100 Hz. Carry both filter states across frames.
                for (i, x) in out.iter_mut().enumerate() {
                    let y = *x * 1.13416381 + state.shelf[0];
                    state.shelf[0] = state.shelf[1] + *x * 0.39721099 - 0.53356935 * y;
                    state.shelf[1] = *x * 0.25014537 - 0.24795083 * y;
                    // Blend some dry signal back in to soften the treble lift.
                    *x = if profile == 651 {
                        let blend = prev + (next - prev) * ((i + 1) as f64 / 160.);
                        (*x + (0.66 - 0.09 * blend) * (y - *x)) * (1. + 0.025 * blend)
                    } else {
                        y
                    };
                }
            }
            self.amp = amp;
            self.hz = hz;
            self.contour.apply(&mut out, 96);
            if self.profile == 661 {
                star_headroom(&mut self.star_gain, &mut out);
            }
            return out.map(|y| (soft_peak(y as f32) * 32768.).round() as i16);
        }
        if self.profile != 0 {
            return self.trajectory(hz, amp, angles, bands);
        }
        let state = self.epochs.get_or_insert_with(|| Box::default());
        // These variants share 130's phase excursions and filtered-only noise.
        // Altering pressure leaves the random phase sequence untouched.
        let variant = kind;
        let experiment = if timing(variant) || clarity(variant) {
            199
        } else {
            kind
        };
        let linear_phase = matches!(experiment, 195..=208);
        let kind = if kind >= 56 { 47 } else { kind };
        if experiment >= 56 {
            state.unvoiced(
                if timing(variant) { variant } else { experiment },
                bands,
                &mut noise,
            );
            if clarity(variant) {
                let cutoff = match variant {
                    197 => 185.,
                    209 => 215.,
                    _ => 222.,
                };
                Epochs::highpass(&mut state.hp, cutoff, &mut noise[..160]);
            }
        } else if kind >= 48 {
            let mut breath = [0.; 280];
            let upper = std::array::from_fn(|b| bands[b] * Epochs::fraction(kind, b).sqrt());
            state.unvoiced(40, &upper, &mut breath);
            for j in 0..160 {
                noise[j] += breath[j];
            }
        } else if kind >= 32 {
            let w = match kind {
                32..=35 => 0.,
                36..=39 => 0.35,
                _ => 1.,
            };
            if w > 0. {
                let mut breath = [0.; 280];
                state.unvoiced(kind, bands, &mut breath);
                for j in 0..160 {
                    noise[j] = noise[j] * (1f64 - w).sqrt() + breath[j] * w.sqrt();
                }
            }
        } else if kind >= 28 {
            let mut breath = [0.; 280];
            state.unvoiced(kind, bands, &mut breath);
            for j in 0..160 {
                noise[j] = noise[j] * 0.94 + breath[j] * (1f64 - 0.94 * 0.94).sqrt();
            }
        } else if (8..16).contains(&kind) {
            state.unvoiced(kind, bands, &mut noise);
        }
        let mut out = [0.; 160];
        // Large pitch jumps need separate old and new trajectories.
        // Retuning a still-decaying partial would cause an audible glide.
        let reset = self.hz == 0. || (hz / self.hz).log2().abs() > 0.18;
        let old_blend = if linear_phase {
            state.cycle
        } else {
            0.5 - 0.5 * (PI * state.cycle).cos()
        };
        let mut old_phase = TAU * state.cycle;
        let old_offsets: [f64; 56] = std::array::from_fn(|i| {
            state.left[i] + old_blend * wrap(state.right[i] - state.left[i])
        });
        let alpha = if kind >= 48 {
            0.42
        } else if kind >= 32 {
            0.25
        } else if kind >= 16 {
            0.45
        } else if kind & 4 == 0 {
            0.56
        } else {
            0.
        };
        let start = if reset { hz } else { self.hz };
        for (j, sample) in out.iter_mut().enumerate() {
            let t = ((j as f64 + 0.5) / 112.).min(1.);
            let pitch = start + (hz - start) * t;
            if state.cycle >= 1. {
                state.pulse(kind, pitch);
                if experiment >= 56 {
                    state.pressure = 1. + (state.pressure - 1.) * 0.38;
                }
            }
            let blend = if linear_phase {
                state.cycle
            } else {
                0.5 - 0.5 * (PI * state.cycle).cos()
            };
            let phase = TAU * state.cycle;
            let mut y = 0.;
            let speech = if matches!(variant, 234 | 242) {
                t * t * (3. - 2. * t)
            } else {
                t
            };
            let rise = speech.powf(0.7);
            let fall = (1. - speech).powf(if matches!(variant, 222 | 231) {
                1.12
            } else {
                0.7
            });
            for i in 0..56 {
                let a = self.amp[i];
                let b = amp[i];
                if a == 0. && b == 0. {
                    continue;
                }
                let k = (i + 1) as f64;
                let offset = state.left[i] + blend * wrap(state.right[i] - state.left[i]);
                if reset || a == 0. || b == 0. {
                    if a > 0. {
                        y += a
                            * fall
                            * (k * old_phase + alpha * state.angles[i] + old_offsets[i] + 0.5 * PI)
                                .sin();
                    }
                    if b > 0. {
                        y += b * rise * (k * phase + alpha * angles[i] + offset + 0.5 * PI).sin();
                    }
                } else {
                    let tract =
                        alpha * state.angles[i] + t * wrap(alpha * (angles[i] - state.angles[i]));
                    let t = speech;
                    let transition = if matches!(experiment, 199 | 201) {
                        t + 0.65 * ((a - b) / (a + b + 1e-9)).max(0.) * t * (1. - t)
                    } else {
                        t
                    };
                    let mag = a + (b - a) * transition;
                    y += mag * (k * phase + tract + offset + 0.5 * PI).sin();
                }
            }
            old_phase += TAU * self.hz * state.period / 8000.;
            *sample =
                noise[j] + y * (1. + (state.pressure - 1.) * (PI * state.cycle).sin().powi(2));
            state.cycle += pitch * state.period / 8000.;
        }
        state.angles = angles;
        self.amp = amp;
        self.hz = hz;
        self.contour.apply(&mut out, 96);
        out.map(|y| (soft_peak(y as f32) * 32768.).round() as i16)
    }
}

// Protect loud D-STAR speech in floating point, before the PCM soft clipper.
// Use the current 20 ms block only. Ramp into its strongest peak over up
// to 8 ms, respecting earlier peaks, then recover across syllables.
fn star_headroom(gain: &mut f64, block: &mut [f64; 160]) {
    const CEILING: f64 = 0.40;
    let mut limits = [1.0_f64; 160];
    let mut limit = 1.0_f64;
    for (slot, x) in limits.iter_mut().zip(block.iter()).rev() {
        limit = (limit + 1. / 64.).min(1.);
        if x.abs() > CEILING {
            limit = limit.min(CEILING / x.abs());
        }
        *slot = limit;
    }
    for (x, cap) in block.iter_mut().zip(limits) {
        // No boost. Approximately 200 ms to release 63% of the reduction.
        *gain = (*gain + (1. - *gain) / 1600.).min(cap);
        *x *= *gain;
    }
}

#[test]
fn star_headroom_handles_edges_and_releases() {
    let mut gain = 1.;
    let mut normal = [0.25; 160];
    star_headroom(&mut gain, &mut normal);
    assert_eq!(normal, [0.25; 160]);
    for pos in [159, 0, 80] {
        let mut hot = [0.1; 160];
        hot[pos] = -1.8;
        star_headroom(&mut gain, &mut hot);
        assert!(hot.iter().all(|s| s.abs() <= 0.400001));
        assert!(gain < 0.31);
    }
    for _ in 0..50 {
        star_headroom(&mut gain, &mut [0.; 160]);
    }
    assert!(gain > 0.99 && gain <= 1.);
}
