//! Construct a single pitch period per packet. Read the old and new
//! waveforms at a shared fractional position so pitch changes do not
//! restart the pulse. Only vary the rate and height at a new cycle.
use super::*;
const SIZE: usize = 256;
pub(super) struct Pulse {
    shape: [f64; SIZE],
    #[cfg(feature = "p25-rust")]
    middle: [f64; SIZE],
    rate: f64,
    jitter: [f64; 2],
    height: f64,
    pitch_mean: f64,
    phase: f64,
    seed: u32,
    phase_old: [f64; 56],
    old: [f64; 56],
    drift: [f64; 56],
    rng: u32,
}
impl Default for Pulse {
    fn default() -> Self {
        Self {
            shape: [0.; SIZE],
            #[cfg(feature = "p25-rust")]
            middle: [0.; SIZE],
            rate: 1.,
            jitter: [0.; 2],
            height: 1.,
            pitch_mean: 150.,
            phase: 0.,
            seed: 51039,
            phase_old: [0.; 56],
            old: [0.; 56],
            drift: [0.; 56],
            rng: 872771,
        }
    }
}
impl Pulse {
    fn sample(table: &[f64; SIZE], cycle: f64) -> f64 {
        let x = cycle * SIZE as f64;
        let j = x as usize;
        let u = x.fract();
        let get = |i: usize| table[i % SIZE];
        let (a, b, c, d) = (get(j + SIZE - 1), get(j), get(j + 1), get(j + 2));
        b + 0.5 * u * (c - a + u * (2. * a - 5. * b + 4. * c - d + u * (3. * (b - c) + d - a)))
    }
    pub(super) fn render(
        &mut self,
        id: u16,
        profile: u16,
        hz: f64,
        last: f64,
        amp: &[f64; 56],
        angles: &[f64; 56],
        noise: &[f64; 280],
    ) -> [f64; 160] {
        let full = profile == P25_PULSE;
        // Smooth voiced pitch only. Consonants can carry a fallback pitch
        // and a single pitch excursion should not switch the blend.
        if full && amp[0] > 0. {
            self.pitch_mean += 0.08 * (hz.clamp(80., 300.) - self.pitch_mean);
        }
        let high = ((self.pitch_mean - 172.) / 48.).clamp(0., 1.);
        // Restore lower midrange on sustained higher voices. Use the smoothed
        // pitch so one pitch jump cannot switch the response. The previous
        // shaped amplitudes remain available for the next crossfade.
        let mut shaped;
        let lift = ((self.pitch_mean - 165.) / 45.).clamp(0., 1.);
        let amp = if full && lift > 0. {
            shaped = *amp;
            for (i, a) in shaped.iter_mut().enumerate() {
                let f = hz * (i + 1) as f64;
                *a *= 1.
                    + lift
                        * (0.033 * (1. - ((f - 680.) / 470.).abs()).max(0.)
                            - 0.006 * ((375. - f) / 160.).clamp(0., 1.));
            }
            &shaped
        } else {
            amp
        };
        let log_blend = profile == 661 || full;
        let coherent = matches!(id, 646 | 651);
        #[cfg(feature = "p25-rust")]
        let mut mid_table = [0.; SIZE];
        // Preserve the pitch clock and the low harmonics. Relax synchrony
        // in the middle of sustained vowels, tapering out at pitch breaks.
        #[cfg(feature = "p25-rust")]
        let variation = if full && last > 0. && hz > 0. {
            (0.14 + 0.93 * high) * (1. - (last / hz).log2().abs() * 5.).max(0.)
        } else {
            0.
        };
        let mut table = [0.; SIZE];
        let (mut old_power, mut new_power) = (0., 0.);
        let mut bridge = [0.; SIZE];
        // The phase response of these first-order all-pass sections
        // spreads an impulse without changing the specified magnitudes.
        let stages = match id {
            0..352 => 4,
            461 => 3,
            475 | 492.. => 4,
            _ => 9,
        };
        for (i, &a) in amp.iter().enumerate() {
            if a == 0. {
                continue;
            }
            let k = (i + 1) as f64;
            let w = TAU * k * hz / 8000.;
            let (si, co) = w.sin_cos();
            let mut offset = 0.;
            for m in 0..stages {
                // For 475, concentrate dispersion below the midrange to
                // restore brief peaks in the upper vowel harmonics.
                let c = if matches!(id, 475 | 492..) {
                    0.81
                } else {
                    0.38
                } + 0.04 * m as f64;
                offset += (-si).atan2(co - c) - (c * si).atan2(1. - c * co);
            }
            let tract_weight = if matches!(id, 461 | 475 | 492..) {
                0.55
            } else {
                0.75
            };
            // Reduce dispersion within each voiced pulse. Keep 646's
            // pitch trajectory, jitter and crossfade timing unchanged.
            if id == 651 {
                offset = if full {
                    (0.49 - 0.029 * lift - 0.10 * ((hz - 155.) / 65.).clamp(0., 1.)) * offset
                } else {
                    offset * 0.68
                };
            }
            let mut phi = offset + tract_weight * angles[i] + PI;
            // Vary pulse shape without shifting pitch or changing the jitter sequence.
            if id >= 419 {
                let low = ((205. - hz) / 85.).clamp(0., 1.);
                let mid = ((hz * k - 380.) / 480.).clamp(0., 1.)
                    * ((2380. - hz * k) / 600.).clamp(0., 1.);
                // Trial 646 keeps successive pulses more coherent on sustained vowels.
                let amount = if coherent { 0.1 } else { 0.58 };
                self.drift[i] =
                    self.drift[i] * 0.76 + amount * (2. * rand_unit(&mut self.rng) - 1.);
                phi += self.drift[i] * mid * low;
                if id >= 565 {
                    // Follow changes in the decoded spectral envelope more
                    // closely on low harmonics. 583 tapers this extra phase
                    // response below 430 Hz to protect the pitch cue.
                    let band = ((1150. - hz * k) / 390.).clamp(0., 1.);
                    let (amount, weight) = match id {
                        565 => (0.69, band),
                        569 => (0.93 * ((hz - 85.) / 100.).clamp(0., 1.), band),
                        _ => (
                            0.62 + 0.22 * ((hz - 115.) / 95.).clamp(0., 1.),
                            band * ((hz * k - 210.) / 220.).clamp(0., 1.),
                        ),
                    };
                    let response = if coherent { 0.3 } else { 1. };
                    phi += response * amount * weight * angles[i];
                }
                if id == 485 {
                    // Allow the lower partials to evolve even on higher voices.
                    let band = ((1100. - hz * k) / 380.).clamp(0., 1.);
                    phi += self.drift[i] * band * 1.25;
                }
            }
            let prior = self.old[i];
            let difference = wrap(self.phase_old[i] - phi);
            self.phase_old[i] = phi;
            let (mut s, mut c) = phi.sin_cos();
            let (ds, dc) = (TAU * k / SIZE as f64).sin_cos();
            if id >= 390 && prior > 0. {
                // The linear crossfade loses energy when two partials have
                // diverged in phase. Construct a correction waveform for the
                // midpoint using the shortest angular path. Its contribution
                // goes to zero at either end of the crossfade.
                let (dy, dx) = difference.sin_cos();
                let (my, mx) = (0.5 * difference).sin_cos();
                let linear = 0.5 * (prior + a);
                let disparity = (prior - a).abs() / (prior + a + 1e-12);
                let mag = if log_blend {
                    // Interpolate in log amplitude when both harmonics exist.
                    // A fading harmonic should not mask the next one.
                    let reference = linear * (1. - 0.1 * disparity * disparity);
                    let m = if full {
                        // Move upper partials toward geometric interpolation to
                        // limit masking across frames. Keep the pitch clock intact.
                        let blend = 0.71 + 0.14 * ((hz * k - 1000.) / 700.).clamp(0., 1.);
                        blend * (a * prior).sqrt() + (1. - blend) * reference
                    } else {
                        (a * prior).sqrt()
                    };
                    old_power += reference * reference;
                    new_power += m * m;
                    m
                } else if id == 390 {
                    linear
                } else {
                    linear * (1. - 0.1 * disparity * disparity)
                };
                let real = mag * mx - 0.5 * (a + prior * dx);
                let imag = mag * my - 0.5 * prior * dy;
                let (mut x, mut y) = (real * c - imag * s, imag * c + real * s);
                for z in &mut bridge {
                    *z += x;
                    (x, y) = (x * dc - y * ds, y * dc + x * ds);
                }
            }
            #[cfg(feature = "p25-rust")]
            let mix = if full {
                let f = hz * k;
                ((f - 780.) / 330.).clamp(0., 1.) * ((2230. - f) / 320.).clamp(0., 1.)
            } else {
                0.
            };
            for (_j, y) in table.iter_mut().enumerate() {
                #[cfg(feature = "p25-rust")]
                if mix > 0. {
                    mid_table[_j] += a * c * mix;
                }
                *y += c * a;
                (s, c) = (s * dc + c * ds, c * dc - s * ds);
            }
        }
        // Preserve energy across the overlap. Bound compensation on rapidly
        // changing spectra and taper it to zero at both ends of the blend.
        let restore = if log_blend {
            ((old_power + 1e-12) / (new_power + 1e-12)).sqrt().min(1.15) - 1.
        } else {
            0.
        };
        let mut out = [0.; 160];

        let dynamics = if id >= 390 {
            let before = self.old.iter().map(|x| x * x).sum::<f64>().sqrt();
            let after = amp.iter().map(|x| x * x).sum::<f64>().sqrt();
            // Full-rate gain changes already appear in the spectral envelope.
            // A strong crossfade bias repeats the level change every 20 ms.
            let bias = if full {
                0.12 + 0.295 * high
            } else if id >= 400 {
                0.38
            } else {
                0.68
            };
            bias * ((before - after) / (before + after + 1e-9))
        } else {
            0.
        };
        let old = if last == 0. { hz } else { last };
        // Unvoiced packets can carry a fallback pitch far below the adjacent
        // vowel. Use only the voiced endpoint for pulse timing at that join.
        // Optional dips are fractions of its pitch, independent of the fallback.
        let (mut from, mut to) = (old, hz);
        if id >= 440 {
            let (onset, release) = match id {
                440 => (0., 0.),
                646 | 651 => (0.03, 0.03),
                485 | 492.. => (0.19, 0.19),
                475 => (0.10, 0.05),
                _ => (0.075, 0.075),
            };
            if self.old.iter().all(|x| *x == 0.) {
                from = hz * (1. - onset);
            } else if amp.iter().all(|x| *x == 0.) {
                to = old * (1. - release);
            }
        }
        // Bound timing variation to about half a sample per pulse.
        let rough = if full {
            // Reduce high-pitch jitter to preserve upper harmonics on sustained vowels.
            0.000064 * hz.min(185.) * (1. - 0.58 * ((hz - 115.) / 75.).clamp(0., 1.))
        } else {
            match id {
                646 | 651 => 0.002,
                356.. => 0.011,
                _ => 0.014,
            }
        };
        let glide = if coherent { 100. } else { 112. };
        for j in 0..160 {
            let t = (j as f64 / glide).min(1.);
            // Slow the middle of the 374 crossfade to reduce envelope
            // flutter while retaining both endpoints and the midpoint.
            let w = if id >= 565 && self.old[0] > 0. && amp[0] > 0. {
                // Extend only the crossfade between ongoing pulses. Bias it
                // toward the new shape early, leaving the pitch and the
                // voiced/unvoiced transition on their original schedule.
                let (length, skew, speed) = if full {
                    (114. - 4. * high, 0.24 - 0.07 * high, -0.55 + 0.35 * high)
                } else if log_blend {
                    (108., 0.15, -0.08)
                } else if coherent {
                    (108., 0.15, 0.18)
                } else if id >= 583 {
                    (133., 0.55, 0.49)
                } else {
                    (128., 0.37, 0.55)
                };
                let z = (j as f64 / length).min(1.);
                let t = z * (1. + skew) / (1. + skew * z);
                t + speed * t * (1. - t) * (1. - 2. * t) + dynamics * t * (1. - t)
            } else if id >= 390 {
                let speed = if full {
                    -0.48 + 1.04 * high
                } else if id == 390 {
                    0.42
                } else {
                    0.56
                };
                t + speed * t * (1. - t) * (1. - 2. * t) + dynamics * t * (1. - t)
            } else if id == 374 {
                t + 0.22 * t * (1. - t) * (1. - 2. * t)
            } else if id >= 356 {
                t
            } else {
                t * t * (3. - 2. * t)
            };
            if self.phase >= 1. {
                self.phase -= 1.;
                self.rate = 1. + rough * (2. * rand_unit(&mut self.seed) - 1.);
                if full {
                    self.jitter = [self.jitter[1], self.rate - 1.];
                    self.rate = 1.;
                }
                self.height = 1.
                    + (if id >= 374 {
                        0.025
                    } else if id >= 356 {
                        0.065
                    } else {
                        0.14
                    }) * (2. * rand_unit(&mut self.seed) - 1.);
            }
            // Move the waveform read position, never the pitch clock. Linear
            // interpolation keeps the offset continuous across cycle wraps.
            let phase = if full {
                let [a, b] = self.jitter;
                (self.phase + a + (b - a) * self.phase).rem_euclid(1.)
            } else {
                self.phase
            };
            let src = Self::sample(&self.shape, phase) * (1. - w) + Self::sample(&table, phase) * w;
            let src = if id >= 390 {
                src + 4. * w * (1. - w) * Self::sample(&bridge, phase)
            } else {
                src
            };
            let src = src * (1. + 6. * w * (1. - w) * restore);
            // Replace just the selected partials at their shifted phase.
            // Keep the bridge and power compensation of the main pulse.
            #[cfg(feature = "p25-rust")]
            let src = if variation > 0. {
                let dev = phase - self.phase - (phase - self.phase).round();
                let shifted = (phase + dev * variation).rem_euclid(1.);
                src + (Self::sample(&self.middle, shifted) - Self::sample(&self.middle, phase))
                    * (1. - w)
                    + (Self::sample(&mid_table, shifted) - Self::sample(&mid_table, phase)) * w
            } else {
                src
            };
            let mut air = noise[j];
            if (620..=644).contains(&id) {
                // The central second difference emphasizes upper-band
                // noise. Both neighbors stay within this decoded packet.
                let high = 0.25 * (2. * air - noise[j.saturating_sub(1)] - noise[(j + 1).min(159)]);
                // Fade the breath envelope with voicing. Normalize the
                // first two cosine terms for nearly constant mean power.
                let v =
                    if amp[0] > 0. { t } else { 0. } + if self.old[0] > 0. { 1. - t } else { 0. };
                let x = (TAU * phase - if id == 634 { 1.35 } else { 0.52 }).cos();
                let gain = if id < 636 {
                    let q = 0.24 * v;
                    (1. + q * (x + 0.72 * (2. * x * x - 1.))) / (1. + 0.76 * q * q).sqrt()
                } else {
                    let (a, b) = if id == 639 {
                        (0.15, 0.23)
                    } else {
                        (0.08, 0.12)
                    };
                    (1. + v * (a * x + b * (2. * x * x - 1.)))
                        / (1. + 0.5 * (a * a + b * b) * v * v).sqrt()
                };
                air += (gain - 1.) * high;
            }
            out[j] = air + src * (1. + (self.height - 1.) * (PI * phase).sin().powi(2));
            self.phase += (from + (to - from) * t) * self.rate / 8000.;
        }
        #[cfg(feature = "p25-rust")]
        if full {
            self.middle = mid_table;
        }
        self.shape = table;
        self.old = *amp;
        out
    }
}

#[cfg(all(test, feature = "p25-rust"))]
mod tests {
    use super::*;
    #[test]
    fn full_rate_blend_tracks_only_sustained_voicing() {
        let mut pulse = Pulse::default();
        let mut amp = [0.; 56];
        amp[0] = 0.08;
        pulse.render(651, P25_PULSE, 300., 150., &amp, &[0.; 56], &[0.; 280]);
        assert!(pulse.pitch_mean < 172.);
        for _ in 0..20 {
            pulse.render(651, P25_PULSE, 260., 260., &amp, &[0.; 56], &[0.; 280]);
        }
        let high = pulse.pitch_mean;
        assert!(high > 220.);
        pulse.render(651, P25_PULSE, 80., 260., &[0.; 56], &[0.; 56], &[0.; 280]);
        assert_eq!(pulse.pitch_mean, high);
        for _ in 0..20 {
            pulse.render(651, P25_PULSE, 110., 110., &amp, &[0.; 56], &[0.; 280]);
        }
        assert!(pulse.pitch_mean < 172.);
    }
    #[test]
    fn full_rate_pulse_stays_on_pitch() {
        for hz in [80., 120., 220., 350.] {
            let mut pulse = Pulse::default();
            let mut amp = [0.; 56];
            amp[0] = 0.08;
            // Start after the intentional onset ramp.
            pulse.render(651, P25_PULSE, hz, hz, &amp, &[0.; 56], &[0.; 280]);
            let mut sum = pulse.phase;
            let mut movement = 0.;
            for _ in 0..150 {
                pulse.render(651, P25_PULSE, hz, hz, &amp, &[0.; 56], &[0.; 280]);
                sum += 160. * hz / 8000.;
                let err = pulse.phase - sum;
                let delta = (err - err.round()).abs();
                assert!(delta < 1e-8);
                // Reduce high-pitch jitter to preserve upper harmonics on sustained vowels.
                assert!(
                    pulse.jitter[1].abs()
                        <= 0.000064
                            * hz.min(185.)
                            * (1. - 0.58 * ((hz - 115.) / 75.).clamp(0., 1.))
                );
                movement += pulse.jitter[1].abs();
            }
            assert!(movement > 0.01);
        }
    }
}
