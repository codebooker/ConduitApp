//! Construct a single pitch period per packet. Read the old and new
//! waveforms at a shared fractional position so pitch changes do not
//! restart the pulse. Only vary the rate and height at a new cycle.
use super::*;
const SIZE: usize = 256;
pub(super) struct Pulse {
    shape: [f64; SIZE],
    rate: f64,
    height: f64,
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
            rate: 1.,
            height: 1.,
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
        hz: f64,
        last: f64,
        amp: &[f64; 56],
        angles: &[f64; 56],
        noise: &[f64; 280],
    ) -> [f64; 160] {
        let mut table = [0.; SIZE];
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
            let mut phi = offset + tract_weight * angles[i] + PI;
            // Vary pulse shape without shifting pitch or changing the jitter sequence.
            if id >= 419 {
                let low = ((205. - hz) / 85.).clamp(0., 1.);
                let mid = ((hz * k - 380.) / 480.).clamp(0., 1.)
                    * ((2380. - hz * k) / 600.).clamp(0., 1.);
                let amount = 0.58;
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
                    phi += amount * weight * angles[i];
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
                let mag = if id == 390 {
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
            for y in &mut table {
                *y += c * a;
                (s, c) = (s * dc + c * ds, c * dc - s * ds);
            }
        }
        let mut out = [0.; 160];
        let dynamics = if id >= 390 {
            let before = self.old.iter().map(|x| x * x).sum::<f64>().sqrt();
            let after = amp.iter().map(|x| x * x).sum::<f64>().sqrt();
            (if id >= 400 { 0.38 } else { 0.68 }) * ((before - after) / (before + after + 1e-9))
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
        let rough = if id >= 356 { 0.011 } else { 0.014 };
        for j in 0..160 {
            let t = (j as f64 / 112.).min(1.);
            // Slow the middle of the 374 crossfade to reduce envelope
            // flutter while retaining both endpoints and the midpoint.
            let w = if id >= 565 && self.old[0] > 0. && amp[0] > 0. {
                // Extend only the crossfade between ongoing pulses. Bias it
                // toward the new shape early, leaving the pitch and the
                // voiced/unvoiced transition on their original schedule.
                let (length, skew, speed) = if id >= 583 {
                    (133., 0.55, 0.49)
                } else {
                    (128., 0.37, 0.55)
                };
                let z = (j as f64 / length).min(1.);
                let t = z * (1. + skew) / (1. + skew * z);
                t + speed * t * (1. - t) * (1. - 2. * t) + dynamics * t * (1. - t)
            } else if id >= 390 {
                let speed = if id == 390 { 0.42 } else { 0.56 };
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
                self.height = 1.
                    + (if id >= 374 {
                        0.025
                    } else if id >= 356 {
                        0.065
                    } else {
                        0.14
                    }) * (2. * rand_unit(&mut self.seed) - 1.);
            }
            let src = Self::sample(&self.shape, self.phase) * (1. - w)
                + Self::sample(&table, self.phase) * w;
            let src = if id >= 390 {
                src + 4. * w * (1. - w) * Self::sample(&bridge, self.phase)
            } else {
                src
            };
            let mut air = noise[j];
            if id >= 620 {
                // The central second difference emphasizes upper-band
                // noise. Both neighbors stay within this decoded packet.
                let high = 0.25 * (2. * air - noise[j.saturating_sub(1)] - noise[(j + 1).min(159)]);
                // Fade the breath envelope with voicing. Normalize the
                // first two cosine terms for nearly constant mean power.
                let v =
                    if amp[0] > 0. { t } else { 0. } + if self.old[0] > 0. { 1. - t } else { 0. };
                let x = (TAU * self.phase - if id == 634 { 1.35 } else { 0.52 }).cos();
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
            out[j] = air + src * (1. + (self.height - 1.) * (PI * self.phase).sin().powi(2));
            self.phase += (from + (to - from) * t) * self.rate / 8000.;
        }
        self.shape = table;
        self.old = *amp;
        out
    }
}
