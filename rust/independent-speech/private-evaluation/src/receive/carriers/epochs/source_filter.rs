//! Independent all-pole control. Estimate autocorrelation directly from
//! harmonic power, then use Levinson recursion with bounded reflection
//! coefficients. Excitation mixes dispersed fractional pulses with noise.
use super::*;
const N: usize = 18;
#[derive(Default)]
struct Resonator {
    a: [f64; N],
    gain: f64,
    memory: [f64; N],
}
impl Resonator {
    fn fit(amp: &[f64; 56], hz: f64, width: f64, air: f64) -> Self {
        let omega = TAU * hz / 8000.;
        let mut r = [0.; N + 1];
        for (i, &v) in amp.iter().enumerate() {
            if v == 0. {
                continue;
            }
            for (m, x) in r.iter_mut().enumerate() {
                *x += 0.5 * v * v * (omega * ((i + 1) * m) as f64).cos();
            }
        }
        let total = r[0];
        if total < 1e-14 {
            return Self::default();
        }
        for (m, x) in r.iter_mut().enumerate() {
            *x *= (-PI * width * m as f64 / 8000.).exp() / total;
        }
        r[0] += 0.002;
        let mut err = r[0];
        let mut a = [0.; N];
        for m in 0..N {
            let mut d = r[m + 1];
            for j in 0..m {
                d -= a[j] * r[m - j];
            }
            let k = (d / err).clamp(-0.985, 0.985);
            let old = a;
            for j in 0..m {
                a[j] -= k * old[m - j - 1];
            }
            a[m] = k;
            err *= 1. - k * k;
        }
        let mut sum = 0.;
        for k in 1..=(4000. / hz) as usize {
            let w = omega * k as f64;
            let (s, c) = w.sin_cos();
            let (mut x, mut y) = (c, s);
            let (mut re, mut im) = (1., 0.);
            for v in a {
                re -= v * x;
                im -= v * y;
                (x, y) = (x * c - y * s, y * c + x * s);
            }
            sum += 1. / (re * re + im * im + 1e-12);
        }
        let gain = (total / ((1. - air) * sum * hz / 4000. + air / err)).sqrt();
        Self {
            a,
            gain,
            memory: [0.; N],
        }
    }
    fn sample(&mut self, x: f64) -> f64 {
        let mut y = x * self.gain;
        for i in 0..N {
            y += self.a[i] * self.memory[i];
        }
        self.memory.copy_within(..N - 1, 1);
        self.memory[0] = y;
        y
    }
}
pub(super) struct Tract {
    seed: u32,
    phase: f64,
    rate: f64,
    hz: f64,
    delay: [f64; 3],
    pulse: [f64; 7],
    prior: [f64; 160],
    filter: Resonator,
}
impl Default for Tract {
    fn default() -> Self {
        Self {
            seed: 3679,
            phase: 1.,
            rate: 1.,
            hz: 0.,
            delay: [0.; 3],
            pulse: [0.; 7],
            prior: [0.; 160],
            filter: Resonator::default(),
        }
    }
}
impl Tract {
    pub(super) fn render(&mut self, hz: f64, amp: &[f64; 56], noise: &[f64; 280]) -> [f64; 160] {
        let old = if self.hz == 0. { hz } else { self.hz };
        let air = 0.035;
        let width = 24.;
        let stages = 3;
        // Warm the new filter on the prior excitation and crossfade outputs.
        // No future input word is used.
        let mut next = Resonator::fit(amp, hz, width, air);
        for &x in &self.prior {
            next.sample(x);
        }
        let mut out = [0.; 160];
        for j in 0..160 {
            let t = (j as f64 / 112.).min(1.);
            let speed = (old + (hz - old) * t) / 8000.;
            if self.phase >= 1. {
                self.phase -= 1.;
                self.rate = 1. + (rand_unit(&mut self.seed) - 0.5) * 0.034;
                let frac = self.phase / speed;
                for (i, v) in self.pulse.iter_mut().enumerate() {
                    let d = i as f64 - 3. + frac;
                    let sinc = if d.abs() < 1e-8 {
                        1.
                    } else {
                        (PI * d).sin() / (PI * d)
                    };
                    *v = -sinc * (0.5 + 0.5 * (PI * d / 4.).cos()) / speed.sqrt();
                }
            }
            self.phase += speed * self.rate;
            let mut x = self.pulse[0] + speed.sqrt();
            self.pulse.copy_within(1.., 0);
            self.pulse[6] = 0.;
            for i in 0..stages {
                let c = 0.38 + 0.04 * i as f64;
                let y = self.delay[i] - c * x;
                self.delay[i] = x + c * y;
                x = y;
            }
            x = x * (1f64 - air).sqrt()
                + air.sqrt() * (rand_unit(&mut self.seed) - 0.5) * 12f64.sqrt();
            self.prior[j] = x;
            let w = t * t * (3. - 2. * t);
            out[j] = noise[j] + self.filter.sample(x) * (1. - w) + next.sample(x) * w;
        }
        self.filter = next;
        self.hz = hz;
        out
    }
}
