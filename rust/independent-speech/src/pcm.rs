//! Experimental floating-point analysis and synthesis. No wire format.
use std::f32::consts::TAU;
pub const RATE: f32 = 8000.;
pub const N: usize = 160;
pub type Samples = [i16; N];
const H: usize = 66;
const B: usize = 40;

#[derive(Clone, Debug)]
pub struct Model {
    pub pitch_hz: Option<f32>,
    pub periodicity: f32,
    pub voiced_power: f32,
    pub rms: f32,
    pub harmonics: [f32; H],
    pub noise: [f32; B],
}

#[derive(Default)]
pub struct Analyzer {
    last: Option<[f32; N]>,
}

fn correlation(x: &[f32], lag: usize) -> f32 {
    let mut xy = 0.;
    let mut energy = 0.;
    for (&a, &b) in x.iter().skip(lag).zip(x) {
        xy += a * b;
        energy += a * a + b * b;
    }
    2. * xy / energy.max(1e-15)
}

fn pitch(x: &[f32]) -> (f32, f32) {
    let mut scores = [0.; 135];
    for (lag, score) in scores.iter_mut().enumerate().skip(19) {
        *score = correlation(x, lag);
    }
    let peak = (20..=133).map(|i| scores[i]).fold(0., f32::max);
    for i in 20..=133 {
        let [l, c, r] = [scores[i - 1], scores[i], scores[i + 1]];
        if c >= l && c > r && c >= peak * 0.925 && c > 0. {
            let delta = 0.5 * (r - l) / (2. * c - l - r).max(1e-8);
            return (RATE / (i as f32 + delta).clamp(20., 133.), c);
        }
    }
    (0., 0.)
}

fn magnitude(x: &[f32], hz: f32) -> f32 {
    let (s, c) = (TAU * hz / RATE).sin_cos();
    let (mut a, mut b) = (0., 0.);
    for &v in x {
        (a, b) = (v + a * c - b * s, a * s + b * c);
    }
    (a * a + b * b).sqrt()
}

fn scale(x: &mut [f32], power: f32) {
    let energy = x.iter().map(|v| v * v).sum::<f32>();
    let factor = (2. * power / energy.max(1e-15)).sqrt();
    for v in x {
        *v *= factor;
    }
}

impl Analyzer {
    pub fn analyze(&mut self, input: &Samples) -> Model {
        let mean = input.iter().map(|&v| v as f32).sum::<f32>() / N as f32;
        let mut x = input.map(|v| (v as f32 - mean) / 32768.);
        let power = x.iter().map(|v| v * v).sum::<f32>() / N as f32;
        let mut history = [0.; 2 * N];
        history[N..].copy_from_slice(&x);
        let start = match self.last.replace(x) {
            Some(last) => {
                history[..N].copy_from_slice(&last);
                0
            }
            None => N,
        };
        let (mut hz, mut score) = pitch(&history[start..]);
        // A strong new onset can be obscured by the previous period.
        if start == 0 && score < 0.9 && power > 1e-9 {
            let now = pitch(&x);
            if now.1 > 0.93 {
                (hz, score) = now;
            }
        }
        let voiced = if power < 1e-9 {
            0.
        } else {
            ((score - 0.48) / 0.46).clamp(0., 1.)
        };
        let mut model = Model {
            pitch_hz: (voiced > 0.).then_some(hz),
            periodicity: score,
            voiced_power: voiced,
            rms: power.sqrt(),
            harmonics: [0.; H],
            noise: [0.; B],
        };
        for (i, v) in x.iter_mut().enumerate() {
            *v *= 0.5 - 0.5 * (TAU * i as f32 / N as f32).cos();
        }
        if voiced > 0. {
            for (h, amp) in model.harmonics.iter_mut().enumerate() {
                let f = (h + 1) as f32 * hz;
                if f >= RATE / 2. {
                    break;
                }
                *amp = magnitude(&x, f);
            }
            scale(&mut model.harmonics, power * voiced);
        }
        if voiced < 1. {
            for (b, amp) in model.noise.iter_mut().enumerate() {
                *amp = magnitude(&x, 100. * b as f32 + 50.);
            }
            scale(&mut model.noise, power * (1. - voiced));
        }
        model
    }
}

pub struct Synth {
    hz: f32,
    phase: f32,
    last_h: [f32; H],
    last_n: [f32; B],
    noise_phase: [f32; B],
    rng: u32,
    pub clipped: u64,
}

fn random(seed: &mut u32) -> f32 {
    *seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
    (*seed >> 8) as f32 / 16777216.
}

impl Default for Synth {
    fn default() -> Self {
        let mut rng = 19;
        Self {
            hz: 0.,
            phase: 0.,
            last_h: [0.; H],
            last_n: [0.; B],
            noise_phase: std::array::from_fn(|_| TAU * random(&mut rng)),
            rng,
            clipped: 0,
        }
    }
}

impl Synth {
    pub fn render(&mut self, m: &Model) -> Samples {
        self.render_mapped(m, |x| x)
    }

    /// Apply a sample transfer in normalized units before PCM rounding.
    pub fn render_mapped(&mut self, m: &Model, transfer: impl Fn(f32) -> f32) -> Samples {
        let mut output = [0i16; N];
        if self.hz == 0. {
            self.hz = m.pitch_hz.unwrap_or(0.);
        }
        let target = m.pitch_hz.unwrap_or(self.hz);
        let steps: [f32; B] =
            std::array::from_fn(|b| TAU * 100. * (b as f32 + random(&mut self.rng)) / RATE);
        for (i, sample) in output.iter_mut().enumerate() {
            let mix = ((i + 1) as f32 / 80.).min(1.);
            let hz = self.hz + mix * (target - self.hz);
            let mut sum = 0.;
            for (h, (&prev, &next)) in self.last_h.iter().zip(&m.harmonics).enumerate() {
                let k = (h + 1) as f32;
                if k * hz >= RATE / 2. {
                    break;
                }
                if prev != 0. || next != 0. {
                    sum += (prev + mix * (next - prev))
                        * (self.phase * k + ((h * h) % 67) as f32 * (TAU / 67.)).sin();
                }
            }
            self.phase = (self.phase + TAU * hz / RATE) % TAU;
            for (b, p) in self.noise_phase.iter_mut().enumerate() {
                let a = self.last_n[b] + mix * (m.noise[b] - self.last_n[b]);
                if a != 0. {
                    sum += a * p.sin();
                }
                *p = (*p + steps[b]) % TAU;
            }
            let v = (transfer(sum) * 32768.).round();
            if !(-32768.0..=32767.0).contains(&v) {
                self.clipped += 1;
            }
            *sample = v as i16;
        }
        self.last_h = m.harmonics;
        self.last_n = m.noise;
        self.hz = target;
        output
    }
}
