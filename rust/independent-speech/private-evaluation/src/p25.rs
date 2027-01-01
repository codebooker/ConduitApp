//! Experimental P25 full-rate network speech. One state per continuous talker.
//! The transport supplies corrected 88-bit payloads, without RF framing or FEC.
use super::{center, dct, inverse, mixed, receive::FullRateVoice};
use independent_speech::pcm::Samples;
mod tables;
use tables::*;

pub type Frame = [u8; 11];

struct Layout {
    pitch: u8,
    n: usize,
    bands: usize,
    blocks: [usize; 6],
    widths: &'static [u8],
}
impl Layout {
    fn new(pitch: u8) -> Self {
        let n = (60647 * ((2 * pitch as usize + 81) >> 3)) >> 16;
        let start = (n - 9) * (n + 6) / 2;
        Self {
            pitch,
            n,
            bands: n.div_ceil(3).min(12),
            blocks: std::array::from_fn(|i| ((BLOCK[n - 9] >> (28 - i * 4)) & 15) as usize),
            widths: &WIDTH[start..start + n - 1],
        }
    }
    fn hz(&self) -> f64 {
        16000. / (self.pitch as f64 + 39.5)
    }
    fn band(&self, i: usize) -> usize {
        (i / 3).min(self.bands - 1)
    }
    // Map spectral planes to wire positions, skipping pitch, gain and voicing.
    fn planes(&self, mut visit: impl FnMut(usize, u8, usize)) {
        let mut pos = 9;
        for bit in (0..10).rev() {
            for (i, &w) in self.widths.iter().enumerate() {
                if bit < w {
                    if pos == 48 {
                        pos += self.bands + 2;
                    }
                    visit(i, bit, pos);
                    pos += 1;
                }
            }
        }
        debug_assert_eq!(pos, 84);
    }
    fn scales(&self) -> Vec<f64> {
        let start = (self.n - 9) * 5;
        let mut s = GAIN[start..start + 5].to_vec();
        for len in self.blocks {
            for k in 0..len - 1 {
                let w = self.widths[s.len()] as usize;
                s.push(if w == 0 { 0 } else { STEP[k * 10 + w - 1] });
            }
        }
        s.into_iter().map(|x| x as f64 / 65536.).collect()
    }
}
struct Params {
    layout: Layout,
    voice: u16,
    gain: usize,
    indices: [u16; 55],
    sync: u8,
}
impl Params {
    fn read(b: Frame) -> Option<Self> {
        let pitch = (b[0] & 252) | ((b[10] >> 1) & 3);
        if pitch > 207 {
            return None;
        }
        let layout = Layout::new(pitch);
        let word = b.into_iter().fold(0u128, |x, y| (x << 8) | y as u128);
        let shift = 40 - layout.bands;
        let voice = ((word >> shift) & ((1 << layout.bands) - 1)) as u16;
        let gain =
            (((word >> 79) & 7) << 3 | ((word >> (shift - 2)) & 3) << 1 | (word >> 3) & 1) as usize;
        let mut indices = [0; 55];
        layout.planes(|i, bit, pos| indices[i] |= (((word >> (87 - pos)) & 1) as u16) << bit);
        Some(Self {
            layout,
            voice,
            gain,
            indices,
            sync: b[10] & 1,
        })
    }
    fn write(&self) -> Frame {
        let p = self.layout.pitch as u128;
        let g = self.gain as u128;
        let shift = 40 - self.layout.bands;
        let mut word = (p >> 2) << 82
            | (p & 3) << 1
            | (g >> 3) << 79
            | ((g >> 1) & 3) << (shift - 2)
            | (g & 1) << 3
            | (self.voice as u128) << shift
            | self.sync as u128;
        self.layout
            .planes(|i, bit, pos| word |= (((self.indices[i] >> bit) & 1) as u128) << (87 - pos));
        std::array::from_fn(|i| (word >> (80 - i * 8)) as u8)
    }
}
#[derive(Default)]
struct Envelope(Vec<f64>);
impl Envelope {
    fn predict(&self, n: usize) -> Vec<f64> {
        let mut pred = vec![0.; n];
        if self.0.is_empty() {
            return pred;
        }
        let rho = (0.03 * n as f64 - 0.05).clamp(0.4, 0.7);
        for (i, y) in pred.iter_mut().enumerate() {
            let x = ((i + 1) * self.0.len()) as f64 / n as f64;
            let j = x as usize;
            let a = if j == 0 { 0. } else { self.0[j - 1] };
            let b = self.0.get(j).copied().unwrap_or(a);
            *y = rho * (a + x.fract() * (b - a));
        }
        center(&mut pred);
        pred
    }
    // Both ends advance using only the quantized information sent on the wire.
    fn advance(&mut self, p: &Params) {
        let l = &p.layout;
        let mut c = vec![DC[p.gain] as f64 / 2048.];
        for (i, step) in l.scales().into_iter().enumerate() {
            c.push((p.indices[i] as f64 + 0.5 - 0.5 * (1 << l.widths[i]) as f64) * step);
        }
        let means = inverse(&c[..6]);
        let mut next = self.predict(l.n);
        let mut offset = 0;
        let mut j = 6;
        for (m, len) in means.into_iter().zip(l.blocks) {
            c[j - 1] = m;
            for delta in inverse(&c[j - 1..j + len - 1]) {
                next[offset] = (next[offset] + delta).clamp(-10., 13.);
                offset += 1;
            }
            j += len - 1;
        }
        self.0 = next;
    }
}

#[derive(Default)]
pub struct Decoder {
    env: Envelope,
    voice: FullRateVoice,
}
impl Decoder {
    /// Reserved pitch codes return None without changing synthesis state.
    pub fn decode(&mut self, frame: Frame) -> Option<Samples> {
        let p = Params::read(frame)?;
        self.env.advance(&p);
        let l = &p.layout;
        let hz = l.hz();
        // With no periodic base, bring out consonant detail below the hiss band.
        // With a pitched base, ease back the top end of the diffuse component.
        let pitched = p.voice & (1 << (l.bands - 1)) != 0;
        let mut voiced = [0.; 56];
        let mut noise = [0.; 40];
        for (i, &v) in self.env.0.iter().enumerate() {
            // Reference amplitude uses two fractional bits and a half-scale oscillator.
            let a = v.exp2() / 16384.;
            let f = (i + 1) as f64 * hz;
            let periodic = p.voice & (1 << (l.bands - 1 - l.band(i))) != 0;
            let air = (f / 3400.).powi(2);
            // Gently reduce the low-mid buildup in the decoded spectrum.
            let low_mid = (1. - ((f - 610.) / 450.).abs()).max(0.);
            let presence = -0.61 * low_mid + 0.15 * air + 1.6 * ((f - 2850.) / 750.).clamp(0., 1.);
            // Restore the upper edge of the speech band on playback only.
            // Keep the quantized predictor shared with the encoder untouched.
            let tilt_db = -0.16
                + 0.44 * ((f - 210.) / 520.).clamp(0., 1.)
                + 2.15 * ((f - 3160.) / 375.).clamp(0., 1.);
            // Balance the fundamental and speech midrange during synthesis.
            // This adjustment stays outside the shared predictor.
            let mid = (1. - ((f - 1890.) / 1450.).abs()).max(0.);
            // Playback only. Restore speech midrange without changing the
            // predictor or applying the voiced gain to unpitched consonants.
            let playback_db = presence
                + tilt_db
                + 0.06 * low_mid
                + 0.055 * mid
                + ((f - 2400.) / 850.).clamp(0., 1.) * (if pitched { 0.01 } else { -0.015 })
                + if pitched { 0.06 } else { 0. };
            // Match the balance across voiced and unvoiced intervals. The
            // low band needs less reinforcement when pitch is present.
            // Apply one gain per harmonic before splitting pulse and noise.
            let bass = ((380. - f) / 200.).clamp(0., 1.);
            let upper = ((f - 2300.) / 750.).clamp(0., 1.);
            let balance_db = if pitched {
                0.004 * bass + 0.006 * low_mid + 0.031 * mid + 0.002 * upper + 0.043
            } else {
                0.072 * bass - 0.052 * low_mid - 0.019 * mid + 0.006 * upper - 0.012
            };
            let amplitude = a
                * (1.
                    + 0.011 * mid
                    + if !pitched {
                        0.005 * ((f - 900.) / 1400.).clamp(0., 1.)
                    } else {
                        0.
                    }
                    + 0.016 * (1. - ((f - 2450.) / 750.).abs()).max(0.)
                    + 0.025 * ((153. - f) / 55.).clamp(0., 1.))
                * 10f64.powf((playback_db + balance_db) / 20.);
            if periodic {
                voiced[i] = amplitude * (1. - 0.077 * ((f - 2700.) / 700.).clamp(0., 1.));
            } else {
                let r = (300. / hz).round() as usize;
                let avg = super::mean(&self.env.0[i.saturating_sub(r)..(i + r + 1).min(l.n)]);
                let contrast = 2f64.powf(
                    (0.21 - 0.034 * ((f - 1000.) / 1000.).clamp(0., 1.)) * (v - avg).clamp(-2., 2.),
                );
                let upper = ((f - 2100.) / 1000.).clamp(0., 1.);
                let weight = if pitched {
                    1.02 - 0.12 * upper
                } else {
                    1.13 - 0.13 * upper
                };
                mixed::spread(&mut noise, f, hz, (amplitude * contrast * weight) as f32);
            }
        }
        Some(self.voice.render(hz, voiced, &self.env.0, &noise))
    }
}

// Estimate broadband noise from the fourth difference, normalized by
// 1 + 16 + 36 + 16 + 1. Require a sustained floor and a quiet interval
// so that a consonant or steady voiced sound cannot set it on its own.
#[derive(Default)]
struct NoiseFloor {
    history: [(f64, f64); 28],
    broad: f64,
    recent: [(f64, f64, f64); 12],
    index: usize,
    frames_seen: u8,
    provisional: f64,
    sustained: f64,
    flat_frames: u8,
    power: f64,
}
impl NoiseFloor {
    fn update(&mut self, input: &Samples) -> f64 {
        let high = input
            .windows(5)
            .map(|w| {
                let d = w[0] as f64 - 4. * w[1] as f64 + 6. * w[2] as f64 - 4. * w[3] as f64
                    + w[4] as f64;
                d * d
            })
            .sum::<f64>()
            / (156. * 70.);
        let rms2 = input.iter().map(|&a| (a as f64).powi(2)).sum::<f64>() / 160.;
        self.history[self.index] = (high, rms2);
        self.frames_seen = self.frames_seen.saturating_add(1);
        self.index = (self.index + 1) % self.history.len();
        let mut floor = high;
        let mut peak = high;
        let mut quiet = rms2;
        let mut loud = rms2;
        for &(h, e) in &self.history {
            floor = floor.min(h);
            peak = peak.max(h);
            quiet = quiet.min(e);
            loud = loud.max(e);
        }
        // White noise has comparable normalized second- and fourth-
        // difference power. Demand stable levels before using the faster
        // estimate so that a brief fricative does not set the floor.
        let second = input
            .windows(3)
            .map(|w| {
                let d = w[0] as f64 - 2. * w[1] as f64 + w[2] as f64;
                d * d
            })
            .sum::<f64>()
            / (158. * 6.);
        self.recent.rotate_left(1);
        self.recent[11] = (high, second, rms2);
        let (mut lo, mut hi, mut low, mut h, mut m) = (high, high, rms2, 0., 0.);
        for &(a, b, c) in &self.recent {
            lo = lo.min(a);
            hi = hi.max(a);
            low = low.min(c);
            h += a;
            m += b;
        }
        let startup = self.history[11].1 == 0.
            && rms2 > 100.
            && self.recent[7..].iter().all(|&(a, b, c)| {
                a > 0.5 * rms2
                    && a < 1.8 * rms2
                    && c > 0.55 * rms2
                    && c < 1.8 * rms2
                    && (b - c).abs() < 0.35 * c
            });
        if startup {
            self.power = rms2;
            self.broad = 1.;
        }
        let white = lo > 100. && lo > 0.27 * hi && m > 0.84 * h && m < 1.18 * h && lo > 0.3 * low;

        self.broad += (f64::from(white as u8) - self.broad) * if white { 0.4 } else { 0.04 };
        let target = if white {
            (h / 12.).min(low)
        } else if floor > 100.
            && floor > 0.16 * peak
            && floor > 0.08 * quiet
            && floor < 1.5 * quiet
            && (loud > 4. * quiet || floor > 0.45 * quiet)
        {
            (2. * floor).min(quiet)
        } else {
            0.
        };
        if white && self.power == 0. {
            self.power = target;
            self.broad = 1.;
        }
        self.power += (target - self.power) * if target > self.power { 0.25 } else { 0.025 };
        if high < self.power * 0.1 || self.power < 1. {
            self.power = 0.;
        }
        self.power
    }
}

// A moving, isolated spectral peak can impersonate a voiced fundamental.
// Lock only after consistent movement at a stable level. Follow it briefly
// through speech, limiting removal to the measured interference amplitude.
#[derive(Default)]
struct Sweep {
    hz: f64,
    rate: f64,
    amplitude: f64,
    streak: u8,
    missed: u8,
    phase: f64,
    acceleration: f64,
}
impl Sweep {
    fn project(x: &Samples, hz: f64, rate: f64) -> (f64, f64, f64) {
        // Phase drift between the two 10 ms halves gives a residual
        // frequency in Hz. Rate is the change in Hz per frame.
        let mut z = [(0., 0.); 2];
        for (i, &v) in x.iter().enumerate() {
            let t = i as f64 - 79.5;
            let (s, c) = (std::f64::consts::TAU / 8000. * t * (hz + rate * t / 320.)).sin_cos();
            z[i / 80].0 += c * v as f64;
            z[i / 80].1 -= s * v as f64;
        }
        let [(a, b), (c, d)] = z;
        (
            (a + c) / 80.,
            (b + d) / 80.,
            (a * d - b * c).atan2(a * c + b * d) * 100. / std::f64::consts::TAU,
        )
    }
    fn remove(&mut self, x: &Samples) -> Samples {
        let power = x.iter().map(|&v| (v as f64).powi(2)).sum::<f64>() / 160.;
        if power < 100. {
            *self = Self::default();
            return *x;
        }
        let expected = self.hz + self.rate + self.acceleration;
        let locked = self.streak >= 3;
        let mut hz = expected;
        if !locked {
            // Goertzel bins are 50 Hz apart at 8 kHz / 160 samples.
            // Search beyond the passband so edge leakage cannot masquerade
            // as a moving peak. Only scan while acquiring the sweep.
            let mut best = 0.;
            for bin in 9..=54 {
                let f = bin as f64 * 50.;
                let coef = 2. * (std::f64::consts::TAU * f / 8000.).cos();
                let (mut a, mut b) = (0., 0.);
                for &v in x {
                    (a, b) = (v as f64 + coef * a - b, a);
                }
                let mag = a * a + b * b - coef * a * b;
                if mag > best {
                    best = mag;
                    hz = f;
                }
            }
        }
        if !(480. ..=2650.).contains(&hz) {
            *self = Self::default();
            return *x;
        }
        let (_, _, offset) = Self::project(x, hz, self.rate);
        hz += offset;

        // Consecutive frame centers are 20 ms apart. Resolve the
        // phase advance modulo 50 Hz near the predicted mean frequency.
        // A missed frame breaks that spacing, so skip the correction.
        if locked && self.missed == 0 {
            let (a, b, _) = Self::project(x, hz, self.rate);
            let delta =
                (b.atan2(a) - self.phase) * 50. / std::f64::consts::TAU - (self.hz + hz) * 0.5;
            let error = delta - 50. * (delta / 50.).round();
            hz += 0.75 * error;
            // When a loud syllable masks the peak, favor phase continuity
            // near the predicted sweep instead of chasing a speech harmonic.
            let share = (a * a + b * b) / (2. * power);
            let weight = 0.6 * (1. - (share * 5.).min(1.));
            let step = (b.atan2(a) - self.phase) * 50. / std::f64::consts::TAU
                - (self.hz + expected) * 0.5;
            let phase_hz = expected + (step - 50. * (step / 50.).round());
            hz += weight * (phase_hz - hz);
        }
        let (a, b, _) = Self::project(x, hz, self.rate);
        let amp = a.hypot(b);
        let share = amp * amp / (2. * power);
        if !locked {
            if share < 0.12 || (hz < 650. && share < 0.8) {
                *self = Self::default();
                return *x;
            }
            let diff = hz - self.hz;
            let drift =
                (b.atan2(a) - self.phase) * 50. / std::f64::consts::TAU - (self.hz + hz) * 0.5;
            // Near a turning point the sweep moves very little. Accept
            // a smaller change only for a nearly pure, phase-coherent
            // tone. Require faster movement under overlapping speech.
            let phase_error = (drift - 50. * (drift / 50.).round()).abs();
            let precise =
                share > 0.94 && (amp - self.amplitude).abs() < 0.06 * amp && phase_error < 0.8;
            let minimum = if precise {
                1.6
            } else if share > 0.6 {
                2.
            } else {
                10.
            };
            let coherent = phase_error < 1.1;
            if self.streak > 0
                && coherent
                && (minimum..=48.).contains(&diff.abs())
                && (self.streak == 1 || ((diff - self.rate).abs() < 4. && diff * self.rate > 0.))
                && (amp - self.amplitude).abs() < 0.1 * amp
            {
                self.streak += 1;
                self.rate = diff;
            } else {
                self.streak = 1;
                self.rate = 0.;
            }
            self.phase = b.atan2(a);
            self.hz = hz;
            // Acquire one frame earlier only for an isolated moving
            // peak with a closely matched amplitude.
            if self.streak == 2
                && (precise || diff.abs() >= 4.)
                && share > 0.88
                && (amp - self.amplitude).abs() < 0.08 * amp
            {
                self.streak = 3;
            }
            self.amplitude = amp;
            if self.streak < 3 {
                return *x;
            }
        } else {
            if offset.abs() > 28. || amp < 0.45 * self.amplitude || amp > 1.75 * self.amplitude {
                self.missed += 1;
                self.hz = expected;
                if self.missed > 4 {
                    *self = Self::default();
                    return *x;
                }
                // Coast for at most four frames without learning from the voice.
                // Only subtract energy near the prediction, capped by the last lock.
                let (a, b, _) = Self::project(x, expected, self.rate);
                let level = a.hypot(b);
                if level < self.amplitude * 0.25 {
                    return *x;
                }
                let gain = 0.7 * (self.amplitude / level).min(1.);
                return self.subtract(x, expected, (a, b), gain, 1.);
            }
            self.missed = 0;
            let change = 0.4 * (hz - self.hz - self.rate);
            // Smooth and limit curvature so a single noisy frame cannot steer the sweep.
            self.acceleration += 0.25 * (change.clamp(-7., 7.) - self.acceleration);
            self.rate = (self.rate + change).clamp(-48., 48.);
            self.phase = b.atan2(a);
            self.hz = hz;
            if share > 0.8 {
                self.amplitude += 0.1 * (amp - self.amplitude);
            }
        }
        let gain = if share > 0.90 {
            1.
        } else {
            (self.amplitude / amp).min(1.)
        };
        let attenuation = ((1. - share) * 10.).clamp(0.015, 1.);
        let (a, b, _) = Self::project(x, hz, self.rate);
        self.subtract(x, hz, (a, b), gain, attenuation)
    }

    fn subtract(
        &self,
        x: &Samples,
        hz: f64,
        (a, b): (f64, f64),
        gain: f64,
        attenuation: f64,
    ) -> Samples {
        std::array::from_fn(|i| {
            let t = i as f64 - 79.5;
            let (s, c) =
                (std::f64::consts::TAU / 8000. * t * (hz + self.rate * t / 320.)).sin_cos();
            ((x[i] as f64 - gain * (a * c - b * s)) * attenuation).round() as i16
        })
    }
}

#[derive(Default)]
pub struct Encoder {
    sweep: Sweep,
    noise: NoiseFloor,
    last: Option<([i16; 160], f64)>,
    env: Envelope,
}
fn flat_pair(prev: &Samples, input: &Samples) -> bool {
    let mut pair = [0.; 320];
    for (dst, &v) in pair.iter_mut().zip(prev.iter().chain(input)) {
        *dst = v as f64;
    }
    let power = pair.iter().map(|x| x * x).sum::<f64>();
    (1..=12).all(|lag| {
        pair.iter()
            .zip(&pair[lag..])
            .map(|(x, y)| x * y)
            .sum::<f64>()
            .abs()
            < power * 0.18
    })
}

fn limit_noise(energy: &mut [f64], l: &Layout, voice: u16) {
    let unvoiced = |i| voice & (1 << (l.bands - 1 - l.band(i))) == 0;
    let diffuse: f64 = energy
        .iter()
        .enumerate()
        .filter(|(i, _)| unvoiced(*i))
        .map(|(_, x)| x)
        .sum();
    // Spectral energy is twice the squared RMS in normalized PCM units.
    let limit = 2. * (760f64 / 32768.).powi(2);
    if diffuse > limit {
        let gain = (limit / diffuse).powf(0.95);
        for (i, e) in energy.iter_mut().enumerate() {
            if unvoiced(i) {
                *e *= gain;
            }
        }
    }
}

impl Encoder {
    // Correlate two consecutive frames with no lookahead. Prefer nearby
    // periods when multiple peaks explain the same harmonics.
    fn track(prev: &Samples, input: &Samples, old: f64, noise: f64) -> (f64, f64) {
        let mut x = [0.; 320];
        for (dst, &src) in x.iter_mut().zip(prev.iter().chain(input)) {
            *dst = src as f64;
        }
        let dc = super::mean(&x);
        for v in &mut x {
            *v -= dc;
        }
        // Smooth only the correlation input, preserving the full spectrum
        // for voicing and energy analysis. Both neighbors are in the
        // existing two-frame window, so no extra samples are buffered.
        if noise > 0. {
            let ratio = noise * 320. / (1. + x.iter().map(|v| v * v).sum::<f64>());
            let weight = (ratio * 1.2).min(0.25);
            let raw = x;
            for i in 1..319 {
                x[i] += weight * (raw[i - 1] + raw[i + 1] - 2. * raw[i]);
            }
        }
        let mut scores = [0.; 125];
        for lag in 19..=124 {
            let mut dot = 0.;
            let mut norm = 1.;
            for i in lag..320 {
                let (a, b) = (x[i], x[i - lag]);
                dot += a * b;
                norm += a * a + b * b;
            }
            scores[lag] = 2. * dot / norm;
        }
        let mut best = -1.;
        let mut period = 72.;
        let mut periodicity = 0.;
        for i in 20..=123 {
            let (a, b, c) = (scores[i - 1], scores[i], scores[i + 1]);
            if b < a || b < c {
                continue;
            }
            let t = i as f64 + (0.5 * (c - a) / (2. * b - a - c).max(1e-9)).clamp(-0.5, 0.5);
            let bias = if old > 0. {
                0.5 * (1. - ((t / old).log2().abs() / 0.62).min(1.))
            } else {
                0.
            };
            let score = b + bias - 0.045 * (t / 20.).log2();
            if score > best {
                best = score;
                period = t;
                periodicity = b;
            }
        }
        if old > 0. && (period / old).log2().abs() > 0.38 && periodicity < 0.87 {
            let t = old.round() as usize;
            if scores[t] > 0.40 && scores[t] + 0.34 > periodicity {
                period = old;
                periodicity = scores[t];
            }
        }
        (period, periodicity)
    }

    pub fn encode(&mut self, input: &Samples) -> Frame {
        let input = &self.sweep.remove(input);
        let (prev, old) = self.last.unwrap_or(([0; 160], 0.));
        let noise = self.noise.update(input);
        let (mut period, periodicity) = Self::track(&prev, input, old, noise);
        self.last = Some((*input, if periodicity > 0.44 { period } else { 0. }));
        if periodicity < 0.4 {
            period = 72.;
        }
        let pitch = (2. * period - 39.5).round().clamp(0., 207.) as u8;
        let l = Layout::new(pitch);
        let hz = l.hz();
        let mut energy = vec![0.; l.n];
        // Sample the spectrum at quarter-harmonic intervals. Integrate the
        // sidebands as well as the peak so consonants survive pitch changes.
        let mut input_window = [0.; 240];
        let tail = &prev[80..];
        for (x, &v) in input_window.iter_mut().zip(tail.iter().chain(input)) {
            *x = v as f64 / 32768.;
        }
        let dc = super::mean(&input_window);
        for (i, x) in input_window.iter_mut().enumerate() {
            *x = (*x - dc) * (1. - (std::f64::consts::TAU * i as f64 / 240.).cos());
        }
        let mut contrast = [0.; 12];
        let mut total = [0.; 12];
        for (i, e) in energy.iter_mut().enumerate() {
            for j in -2i32..=2 {
                let f = hz * (i as f64 + 1. + j as f64 / 4.);
                let (sin, cos) = (std::f64::consts::TAU * f / 8000.).sin_cos();
                let (mut re, mut im) = (0., 0.);
                for &x in &input_window {
                    (re, im) = (x + cos * re - sin * im, sin * re + cos * im);
                }
                let power = (re * re + im * im) * if j.abs() == 2 { 0.5 } else { 1. };
                *e += power;
                if j == 0 {
                    contrast[l.band(i)] += power;
                }
                if j.abs() == 2 {
                    contrast[l.band(i)] -= power;
                }
            }
            total[l.band(i)] += *e;
        }
        let rms = input_window.iter().map(|v| v * v).sum::<f64>() / 360. * 32768. * 32768.;
        // Speech can interrupt the stationary noise test before the main
        // estimate locks. Bridge that interval with a conservative minimum
        // from flat startup frames. Drop it on silence or after 1.1 s.
        // Use this estimate for spectral gain only, never for pitch.
        let (high, second, power) = self.noise.recent[11];
        let first = self.noise.frames_seen == 1;
        if noise > 0. || self.noise.frames_seen > 55 || high < self.noise.provisional * 0.1 {
            self.noise.provisional = 0.;
        } else if self.noise.frames_seen <= 10
            && power > 100.
            && periodicity < 0.30
            && (second - power).abs() < 0.32 * power
            && (high - power).abs() < 0.39 * power
            && (first || (self.noise.recent[10].2 - power).abs() < 0.35 * power)
            && flat_pair(&prev, input)
        {
            self.noise.provisional = if self.noise.provisional > 0. {
                self.noise.provisional.min(power)
            } else {
                power
            };
        }
        let lag = period.round() as usize;
        // Check the candidate period on the original microphone samples.
        // Smoothing alone can make unrelated noise look periodic.
        let mut penalty = 0.;
        if noise > 0. && periodicity > 0.4 {
            let mut dot = 0.;
            let mut norm = 1.;
            for i in lag..320 {
                let val = |j: usize| {
                    if j < 160 {
                        prev[j] as f64
                    } else {
                        input[j - 160] as f64
                    }
                };
                let (a, b) = (val(i), val(i - lag));
                dot += a * b;
                norm += a * a + b * b;
            }
            let raw = 2. * dot / norm;
            penalty = ((0.415 - raw).max(0.)) * (1. - ((periodicity - 0.52) * 4.).clamp(0., 1.));
        }
        let mut voice = 0;
        for i in 0..l.bands {
            let tone = contrast[i] / total[i].max(1e-12);
            let periodic =
                periodicity > 0.4 && periodicity + 0.7 * tone > 0.60 + 0.012 * i as f64 + penalty;
            voice = voice * 2 + u16::from(periodic);
        }
        let noise = noise.max(self.noise.provisional * 0.8);
        let broad = if self.noise.provisional > 0. {
            1.
        } else {
            self.noise.broad
        };
        let ratio = (noise / (1. + rms)).min(1.);
        // Track persistent hiss across frames. Do not alter the initial
        // provisional gain or feed the suppression back into pitch.
        self.noise.sustained += (broad - self.noise.sustained) * 0.08;
        // Extra attenuation is only for sustained noise-only pauses.
        // Any periodicity or correlated speech immediately releases it.
        self.noise.flat_frames = if ratio > 0.5 && periodicity < 0.30 && flat_pair(&prev, input) {
            self.noise.flat_frames.saturating_add(1)
        } else {
            0
        };
        let persistence = ((self.noise.sustained - 0.5) / 0.12).clamp(0., 1.);
        let established = persistence
            * if self.noise.provisional > 0. {
                0.
            } else {
                (broad * 2.).min(1.)
            };
        let confidence = persistence
            * if noise > 0. && self.noise.provisional == 0. {
                ((broad - 0.90) / 0.10).clamp(0., 1.)
            } else {
                0.
            };
        // Hann weights have mean square 3/2. A sinusoid has mean square 1/2.
        let scale = input_window.iter().map(|v| v * v).sum::<f64>()
            / 180.
            / energy.iter().sum::<f64>().max(1e-12);
        for (i, e) in energy.iter_mut().enumerate() {
            let f = (i + 1) as f64 * hz;
            // Account for the extra high-band energy observed after
            // full-rate decoding. Keep the speech-band transition smooth.
            let tilt = -3.0 * confidence * (f / 3300.).min(1.) + 1.2
                - 2.9 * (f / 3300.).min(1.)
                - 2.5 * ((f - 2600.) / 900.).clamp(0., 1.);
            if noise > 0. {
                // Convert the estimated noise power to one harmonic band.
                // Keep a residual instead of switching weak bands off.
                let floor = 2. * noise / (32768. * 32768.) * hz / 4000.;
                let fraction = floor / (*e * scale + floor);
                let base = (1. - 0.995) + 0.995 * (1. - fraction).powi(8);
                // Open strong harmonics first. Crossfade to the quieter
                // pause response as the floor approaches total power.
                let margin = 0.06 * established;
                let keep = ((0.7 + margin - fraction) / (0.55 + margin)).clamp(0., 1.);
                // For steady hiss, soften attenuation of speech peaks
                // while retaining a small residual in weak bands.
                let residual_gain = (1. - fraction).powi(7);
                let original = (1. - fraction).powi(2) * keep.powi(3);
                let speech = (original
                    + (residual_gain - original) * 0.35 * established * (fraction - 0.5))
                    .max(0.)
                    * (1. - ratio).max(0.08).powi(2);
                let pause =
                    (0.00001 + 0.99999 * (1. - fraction).powi(7)) * (1. - ratio).max(0.08).powi(3);
                let activity = ((0.74 - ratio) / 0.48).clamp(0., 1.);
                let reduced = pause + activity * (speech - pause);
                *e *= (base + broad * (reduced - base))
                    * (1. - 0.92 * established * broad * ((ratio - 0.75) / 0.25).clamp(0., 1.));
            }

            if self.noise.flat_frames >= 20 {
                *e *= 1. - 0.8 * established;
            }
            *e *= scale * 10f64.powf(tilt / 10.);
        }
        // Guard high-energy bursts of unvoiced speech. Some receivers
        // synthesize diffuse excitation with much higher peak gain.
        limit_noise(&mut energy, &l, voice);
        let mut residual = self.env.predict(l.n);
        for (v, e) in residual.iter_mut().zip(energy) {
            *v = (16384. * e.sqrt()).max(0.14).log2() - *v;
        }
        let mut means = Vec::new();
        let mut ac = Vec::new();
        let mut offset = 0;
        for len in l.blocks {
            let c = dct(&residual[offset..offset + len]);
            means.push(c[0]);
            ac.extend_from_slice(&c[1..]);
            offset += len;
        }
        let g = dct(&means);
        let distance = |i: usize| (DC[i] as f64 - g[0] * 2048.).abs();
        let gain = (0..64)
            .min_by(|&a, &b| distance(a).total_cmp(&distance(b)))
            .unwrap();
        let mut indices = [0; 55];
        for (i, (&val, step)) in g[1..].iter().chain(&ac).zip(l.scales()).enumerate() {
            let levels = 1 << l.widths[i];
            if levels > 1 {
                indices[i] = (val / step + 0.5 * levels as f64)
                    .floor()
                    .clamp(0., (levels - 1) as f64) as u16;
            }
        }
        let p = Params {
            layout: l,
            voice,
            gain,
            indices,
            sync: 0,
        };
        self.env.advance(&p);
        p.write()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn noise_guard_preserves_voiced_and_quiet_bands() {
        let l = Layout::new(0);
        let mut energy = [0.00001; 9];
        let quiet = energy;
        limit_noise(&mut energy, &l, 0);
        assert_eq!(energy, quiet);
        energy.fill(0.01);
        limit_noise(&mut energy, &l, 0b101);
        assert_eq!(energy[..3], [0.01; 3]);
        assert_eq!(energy[6..], [0.01; 3]);
        assert!(energy[3..6].iter().all(|&x| x > 0. && x < 0.001));
    }
    #[test]
    fn prototype_03_transmit_fixture() {
        // Golden stream from 03 with a changing fundamental and broadband noise.
        let mut tx = Encoder::default();
        let mut seed = 17u32;
        let mut hash = 0xcbf29ce484222325u64;
        for j in 0..64 {
            let pcm = std::array::from_fn(|i| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let saw = ((i + j * 160) % (38 + j / 4)) as i16 - 22;
                (seed >> 21) as i16 - 1024 + saw * 120
            });
            for byte in tx.encode(&pcm) {
                hash = (hash ^ u64::from(byte)).wrapping_mul(0x100000001b3);
            }
        }
        assert_eq!(hash, 0x23732aeaa69627f5);
    }

    #[test]
    fn reference_fields() {
        // Reference digest from decode_frame_vector after P25Wire unpacking.
        // For each pitch, exercise each non-pitch bit separately and a mixed pattern.
        let mut hash = 0xcbf29ce484222325u64;
        for pitch in 0..208u128 {
            let base = ((pitch >> 2) << 82) | ((pitch & 3) << 1);
            let bits = (6..88)
                .filter(|&i| i != 85 && i != 86)
                .map(|i| 1u128 << (87 - i))
                .chain([0x3456789abcdeff123451u128 & !6]);
            for pattern in bits {
                let b: Frame = (base | pattern).to_be_bytes()[5..].try_into().unwrap();
                let p = Params::read(b).unwrap();
                assert_eq!(p.write(), b);
                let l = &p.layout;
                assert_eq!(l.blocks.iter().sum::<usize>(), l.n);
                assert_eq!(l.scales().len(), l.n - 1);
                for (&w, s) in l.widths.iter().zip(l.scales()) {
                    assert_eq!(w > 0, s > 0.);
                }
                for x in [l.n, l.bands, l.pitch as usize, p.voice as usize, p.gain]
                    .into_iter()
                    .chain(p.indices[..l.n - 1].iter().map(|&x| x as usize))
                    .chain([p.sync as usize])
                {
                    hash = (hash ^ x as u64).wrapping_mul(0x100000001b3);
                }
            }
        }
        assert_eq!(hash, 0x22fbaa0bbd0b9ead);
    }
    #[test]
    fn valid_and_reserved() {
        let mut decoder = Decoder::default();
        for p in 0..=255u8 {
            let mut b = [255; 11];
            b[0] = p | 3;
            b[10] = 249 | ((p & 3) << 1);
            assert_eq!(decoder.decode(b).is_some(), p <= 207);
        }
    }
    #[test]
    fn sweep_acquires_near_a_turn_without_muting_steady_tones() {
        let mut sweep = Sweep::default();
        for j in 0..2 {
            let x = std::array::from_fn(|i| {
                let t = (j * 160 + i) as f64 / 8000.;
                let w = std::f64::consts::TAU * t;
                ((1050. * w + 350. * (0.7 * w).sin()).sin() * 234.) as i16
            });
            let y = sweep.remove(&x);
            if j == 0 {
                assert_eq!(x, y);
            } else {
                assert!(y.iter().all(|v| v.abs() < 24));
            }
        }
        for hz in [480., 535., 612., 615., 950., 1295., 2649.] {
            let mut sweep = Sweep::default();
            for j in 0..20 {
                let x = std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    ((std::f64::consts::TAU * hz * t).sin() * 600.) as i16
                });
                assert_eq!(sweep.remove(&x), x);
            }
        }
    }
    #[test]
    fn sweep_rejects_stationary_tones_and_tracks_chirps() {
        for speed in [0., 0.43, 0.55, 0.93, 1.1] {
            let mut sweep = Sweep::default();
            let mut before = 0.;
            let mut after = 0.;
            for j in 0..100 {
                let x = std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let w = std::f64::consts::TAU * t;
                    ((1100. * w + 210. * (speed * w).sin()).sin() * 800.) as i16
                });
                let y = sweep.remove(&x);
                if speed == 0. {
                    assert_eq!(x, y);
                }
                before += x.iter().map(|&a| (a as f64).powi(2)).sum::<f64>();
                after += y.iter().map(|&a| (a as f64).powi(2)).sum::<f64>();
            }
            if speed > 0. {
                assert!(after < before * 0.15, "energy ratio {}", after / before);
            }
            assert_eq!(sweep.remove(&[0; 160]), [0; 160]);
            assert_eq!(sweep.streak, 0);
        }
    }

    #[test]
    fn startup_flatness_rejects_correlated_noise() {
        let mut floor = NoiseFloor::default();
        for _ in 0..310 {
            floor.update(&[0; 160]);
        }
        assert_eq!(floor.frames_seen, u8::MAX);
        let mut seed = 811u32;
        let mut frame = || {
            std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 22) as i16 - 512
            })
        };
        let (a, b) = (frame(), frame());
        assert!(flat_pair(&a, &b));
        let colored = std::array::from_fn(|i| a[i / 2]);
        assert!(!flat_pair(&colored, &colored));
        assert!(!flat_pair(&[0; 160], &[0; 160]));
    }

    #[test]
    fn startup_hiss_bridges_speech_then_resets() {
        let mut tx = Encoder::default();
        let mut seed = 37u32;
        let mut flat = || {
            std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 22) as i16 - 512
            })
        };
        // Find a flat first frame, then interrupt stationary estimation.
        let a = (0..64)
            .map(|_| flat())
            .find(|x| flat_pair(&[0; 160], x))
            .unwrap();
        tx.encode(&a);
        assert!(tx.noise.provisional > 0.);
        let p = tx.noise.provisional;
        for _ in 0..6 {
            let mut voiced = flat();
            for (i, v) in voiced.iter_mut().enumerate() {
                *v += (2400. * (std::f64::consts::TAU * i as f64 / 40.).sin()) as i16;
            }
            tx.encode(&voiced);
            assert_eq!(tx.noise.provisional, p);
        }
        tx.encode(&[0; 160]);
        assert_eq!(tx.noise.provisional, 0.);
        let mut speech = Encoder::default();
        speech.encode(&std::array::from_fn(|i| a[i / 2]));
        assert_eq!(speech.noise.provisional, 0.);
    }

    #[test]
    fn sustained_hiss_does_not_latch_after_silence() {
        let mut tx = Encoder::default();
        let mut seed = 37u32;
        for _ in 0..100 {
            let x = std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 22) as i16 - 512
            });
            tx.encode(&x);
        }
        assert!(tx.noise.sustained > 0.8);
        for _ in 0..100 {
            tx.encode(&[0; 160]);
        }
        assert!(tx.noise.sustained < 0.1);
        assert_eq!(tx.noise.flat_frames, 0);
        assert_eq!(tx.noise.power, 0.);
    }

    #[test]
    fn noise_does_not_hold_voicing_during_pauses() {
        let mut tx = Encoder::default();
        let mut seed = 37u32;
        for j in 0..80 {
            let x = std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 22) as i16 - 512
            });
            let p = Params::read(tx.encode(&x)).unwrap();
            if j > 15 {
                assert_eq!(p.voice, 0);
            }
        }
    }

    #[test]
    fn floor_ignores_short_bursts_and_resets_after_silence() {
        let mut floor = NoiseFloor::default();
        let mut seed = 89u32;
        for j in 0..40 {
            let x = std::array::from_fn(|_| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                (seed >> 22) as i16 - 512
            });
            let power = floor.update(&x);
            if j < 4 {
                assert_eq!(power, 0.);
            }
        }
        assert!(floor.power > 0.);
        assert_eq!(floor.update(&[0; 160]), 0.);
    }

    #[test]
    fn noisy_voice_tracks_pitch_and_predictors_stay_in_sync() {
        let mut tx = Encoder::default();
        let mut rx = Decoder::default();
        let mut seed = 42u32;
        let mut tracked = 0;
        for j in 0..100 {
            let x = std::array::from_fn(|i| {
                seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let noise = (seed >> 20) as f64 - 2048.;
                let phase = std::f64::consts::TAU * (j * 160 + i) as f64 * 135. / 8000.;
                let voice = if j < 32 {
                    0.
                } else {
                    1300. * (phase.sin() + 0.8 * (2. * phase).sin() + 0.55 * (3. * phase).sin())
                };
                (voice + noise) as i16
            });
            let frame = tx.encode(&x);
            let p = Params::read(frame).unwrap();
            if j == 31 {
                assert!(tx.noise.power > 0.);
            }
            if j >= 34 && (p.layout.hz() - 135.).abs() < 6. && p.voice != 0 {
                tracked += 1;
            }
            assert!(rx.decode(frame).is_some());
            assert_eq!(tx.env.0, rx.env.0);
        }
        assert!(tracked >= 60, "tracked {tracked} of 66 frames");
    }

    #[test]
    fn track_harmonic_steps() {
        let mut tx = Encoder::default();
        for hz in (80..=380).step_by(20) {
            for j in 0..20 {
                let pcm = std::array::from_fn(|i| {
                    let phase = std::f64::consts::TAU * (i + 160 * j) as f64 * hz as f64 / 8000.;
                    (2400. * (phase.sin() + 0.75 * (phase * 2.).sin() + 0.45 * (phase * 3.).sin()))
                        as i16
                });
                let p = Params::read(tx.encode(&pcm)).unwrap();
                if j >= 7 {
                    assert!(
                        (p.layout.hz() / hz as f64 - 1.).abs() < 0.04,
                        "{hz} vs {}",
                        p.layout.hz()
                    );
                    assert_ne!(p.voice, 0);
                }
            }
        }
    }
    #[test]
    fn closed_loop() {
        let mut tx = Encoder::default();
        let mut rx = Decoder::default();
        for j in 0..100 {
            let pcm = std::array::from_fn(|i| {
                ((std::f64::consts::TAU * (i + 160 * j) as f64 / 50.).sin() * 2800.) as i16
            });
            let b = tx.encode(&pcm);
            let y = rx.decode(b).unwrap();
            assert_eq!(tx.env.0, rx.env.0);
            if j > 5 {
                assert!(y.iter().any(|x| x.unsigned_abs() > 300));
                assert!((Params::read(b).unwrap().layout.hz() - 160.).abs() < 2.);
            }
        }
    }
}
