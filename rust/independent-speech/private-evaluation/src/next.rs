//! Local A/B encoder with one frame of context on either side.
use super::*;

#[derive(Clone)]
pub(super) struct Context {
    pub flags: u8,
    pub refine: u8,
    pub contour: u8,
    pub pitch: Option<f64>,
    pub strength: f64,
    pub(super) x: [f64; 480],
}

// Normalized autocorrelation between windows separated by lag. Align their
// midpoint to the current 20 ms frame rather than the previous boundary.
pub(super) fn periodicity(x: &[f64; 480], lag: usize) -> f64 {
    let start = 160 - lag / 2;
    let mut aa = 1.;
    let mut bb = 1.;
    let mut ab = 0.;
    for i in start..start + 160 {
        let a = x[i];
        let b = x[i + lag];
        aa += a * a;
        bb += b * b;
        ab += a * b;
    }
    ab / (aa * bb).sqrt()
}
pub(super) fn estimate(x: &[f64; 480], prior: Option<f64>) -> (Option<f64>, f64) {
    estimate_impl::<false>(x, prior)
}
pub(super) fn estimate_impl<const BATCH: bool>(
    x: &[f64; 480],
    prior: Option<f64>,
) -> (Option<f64>, f64) {
    estimate_with_continuity::<BATCH, false>(x, prior)
}

fn estimate_with_continuity<const BATCH: bool, const STABLE: bool>(
    x: &[f64; 480],
    prior: Option<f64>,
) -> (Option<f64>, f64) {
    let pre: [f64; 480] = std::array::from_fn(|j| x[j] - 0.75 * x[j.saturating_sub(1)]);
    let mut scores = [0.; 126];
    if BATCH {
        let [a, b] = [x, &pre].map(|v| dstar_tx::spectrum::correlations::<false>(v, 240));
        for i in 19..126 {
            scores[i] = 0.7 * a[i] + 0.3 * b[i];
        }
    } else {
        for (lag, v) in scores.iter_mut().enumerate().skip(19) {
            *v = 0.7 * periodicity(x, lag) + 0.3 * periodicity(&pre, lag);
        }
    }
    let mut best = 0.;
    let mut winner = None;
    for i in 20..=124 {
        let (l, m, r) = (scores[i - 1], scores[i], scores[i + 1]);
        if m < l || m <= r || m < 0.32 {
            continue;
        }
        let lag = i as f64 + 0.5 * (r - l) / (2. * m - l - r).max(1e-10);
        let freq = 8000. / lag;
        let continuity = prior.map_or(0., |p| {
            0.115 * (1. - ((freq / p).log2().abs() / 0.35).min(1.))
        });
        // A short correlation peak can be a harmonic. Discount large jumps
        // only in proportion to uncertainty. Do not penalize high voices.
        let score = if STABLE {
            let leap = prior.map_or(0., |p| {
                (((freq / p).log2().abs() - 0.16) / 0.4).clamp(0., 1.)
            });
            let trust = ((1. - m) * 8.).clamp(0., 1.);
            m + continuity * 1.35 * trust - 0.055 * (lag / 20.).log2()
                - 0.75 * leap * (1. - m)
        } else {
            m + continuity - 0.055 * (lag / 20.).log2()
        };
        if score > best {
            winner = Some((freq, m));
            best = score;
        }
    }
    match winner {
        Some((hz, m))
            if m > 0.42 || (m > 0.34 && prior.is_some_and(|p| (p / hz).log2().abs() < 0.15)) =>
        {
            (Some(hz), ((m - 0.31) / 0.56).clamp(0., 1.))
        }
        _ => (None, 0.),
    }
}
// The wire pitch bottoms out near 65 Hz. A low vowel can cross that
// boundary within a syllable. Keep its measured period for the voicing
// analysis and let pitch_index saturate only the transmitted pitch.
fn half_rate_pitch(x: &[f64; 480], prior: Option<f64>) -> (Option<f64>, f64) {
    let normal = if cfg!(feature = "pitch-trial-647") {
        estimate_with_continuity::<false, true>(x, prior)
    } else {
        estimate(x, prior)
    };
    extend_low_pitch(x, normal)
}

#[cfg(feature = "dstar-656")]
pub(super) fn star_pitch(x: &[f64; 480], prior: Option<f64>) -> (Option<f64>, f64) {
    extend_low_pitch(x, estimate_with_continuity::<true, true>(x, prior))
}

fn extend_low_pitch(x: &[f64; 480], normal: (Option<f64>, f64)) -> (Option<f64>, f64) {
    if normal.0.is_some() {
        return normal;
    }
    let pre = std::array::from_fn(|j| x[j] - 0.75 * x[j.saturating_sub(1)]);
    let score = |lag| 0.7 * periodicity(x, lag) + 0.3 * periodicity(&pre, lag);
    let mut left = score(124);
    let mut peak = score(125);
    for lag in 125..=138 {
        let right = score(lag + 1);
        if peak >= 0.72 && peak > left && peak >= right {
            // Require upper harmonics as well as a long period. A lone
            // 60 Hz hum also has a strong correlation near lag 133.
            let delta = std::array::from_fn(|j| x[j] - x[j.saturating_sub(1)]);
            if periodicity(&delta, lag) < 0.45 || periodicity(x, 1) > 0.99 {
                return normal;
            }
            let offset = 0.5 * (right - left) / (2. * peak - left - right);
            let hz = 8000. / (lag as f64 + offset);
            return (Some(hz), ((peak - 0.31) / 0.56).clamp(0., 1.));
        }
        left = peak;
        peak = right;
    }
    normal
}
// Center the analysis 18 ms later using only samples already buffered.
#[cfg(feature = "pitch-trial-648")]
fn later_pitch(x: &[f64; 480]) -> (Option<f64>, f64) {
    let mut look = [0.; 480];
    look[..336].copy_from_slice(&x[144..]);
    half_rate_pitch(&look, None)
}

/// Recheck competing periods at syllable edges using only the existing
/// analysis window. Never force a fixed frequency range on a speaker.
#[cfg(feature = "pitch-trial-648")]
fn resolve_partial(
    x: &[f64; 480],
    previous: Option<f64>,
    register: Option<f64>,
    hz: f64,
    strength: f64,
) -> f64 {
    let anchor = if let Some(old) = previous {
        if strength >= 0.9 {
            return hz;
        }
        old
    } else {
        let (Some(next), confidence) = later_pitch(x) else {
            return hz;
        };
        if confidence < 0.36 {
            return hz;
        }
        next
    };
    if (hz / anchor).log2().abs() < 0.42 {
        return hz;
    }
    let mut best = 0.06;
    let mut result = hz;
    let pre = std::array::from_fn(|i| x[i] - 0.75 * x[i.saturating_sub(1)]);
    for lag in 20..=124 {
        let f = 8000. / lag as f64;
        let distance = (f / anchor).log2().abs();
        if distance > 0.33 {
            continue;
        }
        // Only move toward the neighboring pitch when the alternative is
        // at least a quarter octave closer to the established register.
        if register.is_some_and(|r| (f / r).log2().abs() > (hz / r).log2().abs() - 0.25) {
            continue;
        }
        let evidence = 0.7 * periodicity(x, lag) + 0.3 * periodicity(&pre, lag) - distance * 0.3;
        if evidence > best {
            best = evidence;
            result = f;
        }
    }
    result
}

/// A weak high partial can survive the adjacent-frame check when both
/// sides of a consonant are ambiguous. Search the original waveform for
/// a supported lower period, leaving strong notes and high voices alone.
#[cfg(feature = "pitch-trial-649")]
fn recheck_partial(
    x: &[f64; 480],
    prior: Option<f64>,
    register: Option<f64>,
    hz: f64,
    strength: f64,
) -> f64 {
    let Some(center) = register else {
        return hz;
    };
    if center > 160. || hz < center * 1.7 || strength > 0.45 {
        return hz;
    }
    // Preserve a sustained high note even during a weak frame.
    if hz > center * 2.25 && prior.is_some_and(|p| (p / hz).log2().abs() < 0.1) {
        return hz;
    }
    let (next, confidence) = later_pitch(x);
    if confidence > 0.2 && next.is_some_and(|n| (n / hz).log2().abs() < 0.42) {
        return hz;
    }
    let guide = next
        .filter(|n| confidence > 0.25 && (*n / center).log2().abs() < 0.65)
        .unwrap_or(center);
    let mut best = 0.12;
    let mut result = hz;
    for lag in 20..=124 {
        let candidate = 8000. / lag as f64;
        let distance = (candidate / guide).log2().abs();
        if distance > 0.38 {
            continue;
        }
        let evidence = periodicity(x, lag) - 0.25 * distance;
        if evidence > best {
            best = evidence;
            result = candidate;
        }
    }
    result
}
/// At a low-register syllable boundary, look for a competing period
/// supported by the samples and by the scout on either side.
#[cfg(feature = "pitch-trial-650")]
fn reconcile_pitch(
    x: &[f64; 480],
    window: [Option<f64>; 5],
    hz: f64,
    center: f64,
) -> f64 {
    let [past, old, Some(_), future, next] = window else {
        return hz;
    };
    if center > 160. {
        return hz;
    }
    let octaves = |a: f64, b: f64| (a / b).log2().abs();
    let distance = |f| octaves(f, center);
    let Some(guide) = [old, future]
        .into_iter()
        .flatten()
        .filter(|&f| octaves(f, hz) > 0.48 && distance(f) + 0.15 < distance(hz))
        .min_by(|a, b| distance(*a).total_cmp(&distance(*b)))
    else {
        return hz;
    };
    // Retain a clearly periodic note even if it jumps an octave.
    if periodicity(x, (8000. / hz).round().clamp(20., 124.) as usize) > 0.92 {
        return hz;
    }
    let target = (guide * hz).sqrt().clamp(center / 1.28, center * 1.28);
    let octave = (octaves(guide, hz) > 0.7).then_some(hz * if hz < guide { 2. } else { 0.5 });
    let mut best = -0.05;
    let mut result = hz;
    for lag in 20..=124 {
        let f = 8000. / lag as f64;
        let deviation = octaves(f, target);
        if deviation > 0.42 || octaves(f, guide) > 0.48 {
            continue;
        }
        let mut score = periodicity(x, lag) - 0.85 * deviation;
        for neighbor in [past, old, future, next].into_iter().flatten() {
            score += 0.25 * (1. - (octaves(neighbor, f) / 0.5).min(1.));
        }
        if let Some(alt) = octave {
            score += 0.5 * (1. - (octaves(f, alt) / 0.4).min(1.));
        }
        score -= 0.4 * distance(f);
        if score > best {
            best = score;
            result = f;
        }
    }
    result
}

pub(super) fn energy(x: &[f64], f: f64) -> f64 {
    let (s, c) = (2. * PI * f / 8000.).sin_cos();
    let (mut a, mut b) = (0., 0.);
    for &v in x {
        (a, b) = (v + c * a - s * b, s * a + c * b);
    }
    a * a + b * b
}
impl Context {
    pub fn improve_mags(&self, hz: f64, mags: &mut [f64]) {
        self.improve_mags_impl::<false>(hz, mags)
    }
    pub(super) fn improve_mags_impl<const BATCH: bool>(&self, hz: f64, mags: &mut [f64]) {
        // A wider window for low pitches, with a centered Hann taper.
        let half = (11000. / hz).round().clamp(90., 144.) as usize;
        let w: Vector = (0..2 * half)
            .map(|j| 0.5 - 0.5 * (PI * j as f64 / half as f64).cos())
            .collect();
        let window: Vector = w
            .iter()
            .enumerate()
            .map(|(j, &v)| v * self.x[240 + j - half])
            .collect();
        let norm = w.iter().map(|x| x * x).sum::<f64>() * 320.;
        let mut power = vec![0.; mags.len()];
        // Integrate 25 Hz bins over pitch-width bands. Split bins at edges
        // by their actual overlap. Parseval gives sinusoid peak amplitudes.
        let bins = BATCH.then(|| dstar_tx::spectrum::bins::<159>(&window, 25));
        for j in 1..160 {
            let f = j as f64 * 25.;
            let p = 4.
                * bins
                    .as_ref()
                    .map_or_else(|| energy(&window, f), |z| z[j - 1])
                / norm;
            let lower = ((f - 12.5) / hz + 0.5).floor() as usize;
            let upper = ((f + 12.5) / hz + 0.5).floor() as usize;
            for k in lower.max(1)..=upper.min(power.len()) {
                let center = hz * k as f64;
                let overlap = (f + 12.5).min(center + hz * 0.5) - (f - 12.5).max(center - hz * 0.5);
                power[k - 1] += p * overlap.max(0.) / 25.;
            }
        }
        if self.flags & 8 != 0 {
            // Include power from the edges of the current frame. The first
            // three orthogonal sine tapers have independent noise estimates
            // for white noise at a fixed frequency.
            let mut broad = vec![0.; mags.len()];
            for k in 1..=3 {
                let taper: [f64; 160] = std::array::from_fn(|i| {
                    self.x[160 + i] * (PI * k as f64 * (i + 1) as f64 / 161.).sin()
                });
                let bins = BATCH.then(|| dstar_tx::spectrum::bins::<79>(&taper, 50));
                for j in 1..80 {
                    let f = 50. * j as f64;
                    let pos = (f / hz - 1.).clamp(0., (mags.len() - 1) as f64);
                    let p = 4.
                        * bins
                            .as_ref()
                            .map_or_else(|| energy(&taper, f), |z| z[j - 1])
                        / (160. * 80.5 * 3.);
                    broad[pos.floor() as usize] += p * (1. - pos.fract());
                    broad[pos.ceil() as usize] += p * pos.fract();
                }
            }
            for (i, v) in power.iter_mut().enumerate() {
                let unvoiced = 1. - self.strength;
                let mix = 0.78 * unvoiced + 0.16 * self.strength * i as f64 / mags.len() as f64;
                let neighbor =
                    0.5 * (broad[i.saturating_sub(1)] + broad[(i + 1).min(mags.len() - 1)]);
                *v = (1. - mix) * (*v) + mix * (0.68 * broad[i] + 0.32 * neighbor);
            }
        }
        let actual = self.pitch.unwrap_or(hz);
        let emphasis = 0.72 * self.strength;
        let bins = BATCH.then(|| dstar_tx::spectrum::coherent(&window, actual, mags.len()));
        for (i, m) in mags.iter_mut().enumerate() {
            let coherent = 4.
                * bins
                    .as_ref()
                    .map_or_else(|| energy(&window, actual * (i + 1) as f64), |z| z[i])
                / (half * half) as f64;
            let combined = emphasis * coherent + (1. - emphasis) * power[i];
            *m = (0.15 * (*m) * (*m) + 0.85 * combined).sqrt().max(0.125);
        }
    }
    pub fn gain_target(&self, target: f64, history: &History) -> f64 {
        if history.log.is_empty() {
            return target;
        }
        let previous = history.g.exp2()
            * (history.log.iter().map(|x| (2. * x).exp2()).sum::<f64>()
                / (2. * history.log.len() as f64))
                .sqrt();
        // Estimate neighboring changes on the shorter time scale of a ramp.
        let rms = |s: &[f64]| (s.iter().map(|x| x * x).sum::<f64>() / s.len() as f64).sqrt();
        let after = rms(&self.x[320..400]);
        let ratio = (previous / target).clamp(0., 3.);
        let future = (after / target).clamp(0., 3.);
        let correction = (0.15 * (1. - ratio) + 0.07 * (1. - future)).clamp(-0.22, 0.2);
        (target * (1. + correction)).max(0.125)
    }
    pub fn voicing(&self, hz: f64, global: f64) -> [(f64, f64); 8] {
        self.voicing_impl::<false>(hz, global)
    }
    pub(super) fn voicing_impl<const BATCH: bool>(&self, hz: f64, global: f64) -> [(f64, f64); 8] {
        let lag = 8000. / self.pitch.unwrap_or(hz);
        let sample = |p: f64| {
            self.x[p.floor() as usize] * (1. - p.fract()) + self.x[p.ceil() as usize] * p.fract()
        };
        let mut left = [0.; 160];
        let mut right = [0.; 160];
        for j in 0..160 {
            let w = 0.5 - 0.5 * (2. * PI * (j as f64 + 0.5) / 160.).cos();
            let p = 160. + j as f64;
            left[j] = w * sample(p - 0.5 * lag);
            right[j] = w * sample(p + 0.5 * lag);
        }
        let diff: [f64; 160] = std::array::from_fn(|i| left[i] - right[i]);
        let mut e = [0.; 8];
        let mut d = [0.; 8];
        let bins =
            BATCH.then(|| [&left, &right, &diff].map(|x| dstar_tx::spectrum::bins::<80>(x, 50)));
        for j in 1..=80 {
            let f = 50. * j as f64;
            e[(j - 1) / 10] += bins.as_ref().map_or_else(
                || energy(&left, f) + energy(&right, f),
                |z| z[0][j - 1] + z[1][j - 1],
            );
            d[(j - 1) / 10] += bins
                .as_ref()
                .map_or_else(|| energy(&diff, f), |z| z[2][j - 1]);
        }
        std::array::from_fn(|i| {
            let agreement = (1. - (d[i] + 1.) / (e[i] + 1.)).clamp(0., 1.);
            let local = ((agreement - 0.28) / 0.52).clamp(0., 1.);
            let p = if global == 0. {
                0.
            } else {
                0.76 * local + 0.24 * global
            };
            if self.flags & 64 != 0 {
                let lower = i.saturating_sub(1);
                let upper = (i + 1).min(7);
                let near = 1. - (d[lower] + d[upper] + 1.) / (e[lower] + e[upper] + 1.);
                let coherent = (0.84 * agreement + 0.16 * near).clamp(0., 1.);
                let threshold = 0.38 + 0.025 * i as f64;
                let local = (0.5 + (coherent - threshold) * 1.9).clamp(0., 1.);
                let score = if global <= 0. {
                    0.
                } else {
                    0.87 * local + 0.13 * global
                };
                (e[i].sqrt(), score)
            } else {
                (e[i].powf(0.75), p)
            }
        })
    }
}

// A penalty on inter-frame reconstruction error differences is
// equivalent to moving each target partway toward the previous error.
pub(super) fn track_shape(x: &mut [f64], hz: f64, prior: &[f64], history: &History) {
    if prior.is_empty() || prior.len() != history.log.len() {
        return;
    }
    let last = prior.len() - 1;
    let stability = (1. - (hz / history.hz).log2().abs() / 0.4).clamp(0., 1.);
    for (j, value) in x.iter_mut().enumerate() {
        let p = ((j + 1) as f64 * hz / history.hz - 1.).clamp(0., last as f64);
        let sample =
            |v: &[f64]| v[p.floor() as usize] * (1. - p.fract()) + v[p.ceil() as usize] * p.fract();
        let old = sample(prior);
        let error = (sample(&history.log) - old).clamp(-0.8, 0.8);
        let local = 1. / (1. + (*value - old).powi(2));
        *value += 0.30 * stability * local * error;
    }
    center(x);
}

#[derive(Default)]
pub struct NextEncoder {
    pub(super) encoder: Encoder,
    gate: guard::Gate,
    drift: u8,
    path: u8,
    contour: u8,
    pitch: Option<f64>,
    #[cfg(feature = "pitch-trial-648")]
    register: Option<f64>,
    #[cfg(feature = "pitch-trial-650")]
    pub(super) adjacent: Option<[Option<f64>; 5]>,
}
impl NextEncoder {
    pub fn diagnostic(id: u8) -> Option<Self> {
        if id as usize >= probe::LABELS.len() {
            return None;
        }
        let mut e = Self::robust(12);
        e.encoder.history.probe = id;
        Some(e)
    }
    pub fn harmonic(mask: u8) -> Self {
        let mut e = Self::robust(4);
        e.encoder.robust.harmonic = mask;
        e
    }
    #[cfg(test)]
    pub(super) fn shadow(&self) -> &History {
        &self.encoder.secondary
    }
    pub fn pitch_path(mask: u8) -> Self {
        let mut e = Self::predict(20);
        e.path = mask;
        e
    }
    pub fn phase(id: u8) -> Self {
        let mut e = Self::air(2);
        e.encoder.phase = id;
        e
    }
    // Branch only the Blend 1 path. Pitch/strength are set from Context;
    // the analyzer contributes only frame-local RMS. No other profiles use this.
    pub(super) fn fork_blend(&self) -> Self {
        let mut dst = Self::track(7);
        dst.pitch = self.pitch;
        #[cfg(feature = "pitch-trial-648")]
        {
            dst.register = self.register;
            #[cfg(feature = "pitch-trial-650")]
            {
                dst.adjacent = self.adjacent;
            }
        }
        let (a, b) = (&self.encoder, &mut dst.encoder);
        b.history = a.history.clone();
        b.center_mode = a.center_mode;
        b.joint = a.joint;
        b.measured = a.measured.clone();
        b.previous = a.previous;
        b.robust = a.robust.clone();
        b.power = a.power.clone();
        b.broad = a.broad.clone();
        b.modulation = a.modulation.clone();
        dst
    }
    pub fn regime(id: u8) -> Self {
        let mut e = match id {
            1..=5 | 8 => Self::consensus(4),
            6 => Self::drift(1),
            7 => Self::stable(5),
            _ => Self::track(7),
        };
        e.gate.id = id;
        e
    }
    pub fn regime_stats(&self) -> [f64; 6] {
        self.gate.stats
    }
    pub fn detail(id: u8) -> Self {
        let mut e = Self::track(7);
        if id != 0 {
            e.encoder.detail = Some(Box::new(detail::Search::new(id)));
        }
        e
    }
    pub fn upper(id: u8) -> Self {
        let mut e = Self::mid(4);
        let m = e.encoder.modulation.as_mut().unwrap();
        m.anchor = 2;
        m.upper_mode = id;
        e
    }
    pub fn mid(id: u8) -> Self {
        let mut e = Self::track(7);
        e.encoder.modulation.as_mut().unwrap().mid = id;
        e
    }
    pub fn shape(id: u8) -> Self {
        let mut e = Self::track(7);
        e.encoder.modulation.as_mut().unwrap().shape_mode = id;
        e
    }
    pub fn gentle(id: u8) -> Self {
        let mut e = Self::consensus(4);
        let (pitch, secondary) = match id {
            1 => (9, 0.30),
            2 => (1, 0.15),
            3 => (9, 0.15),
            4 => (10, 0.20),
            5 => (11, 0.10),
            _ => return e,
        };
        e.drift = pitch;
        e.encoder.modulation.as_mut().unwrap().secondary_weight = secondary;
        e
    }
    pub fn consensus(id: u8) -> Self {
        let mut e = if id >= 4 {
            Self::stable(5)
        } else {
            Self::track(7)
        };
        e.drift = match id {
            1 | 5 => 6,
            2 | 6 => 7,
            3 => 8,
            4 => 1,
            _ => 0,
        };
        e
    }
    pub fn drift(id: u8) -> Self {
        let mut e = Self::track(7);
        e.drift = id;
        e
    }
    pub fn stable(id: u8) -> Self {
        let mut e = Self::track(7);
        e.encoder.modulation.as_mut().unwrap().stable = id;
        e
    }
    pub fn track(id: u8) -> Self {
        let mut e = Self::trace(6);
        e.encoder.modulation.as_mut().unwrap().track = id;
        e
    }
    pub fn trace(id: u8) -> Self {
        let mut e = Self::modulate(5);
        e.encoder.modulation.as_mut().unwrap().trace = id;
        e
    }
    pub fn modulate(id: u8) -> Self {
        let mut e = Self::air(2);
        if id > 0 {
            e.encoder.modulation = Some(Box::new(modulation::Tracker::new(id)));
        }
        e
    }
    pub fn listen(id: u8) -> Self {
        let mut e = Self::air(2);
        if id != 0 {
            e.encoder.listener = Some(Box::new(listen::Search::new(id)));
        }
        e
    }
    pub fn spacing(id: u8) -> Self {
        match id {
            0 => Self::air(2),
            1 => Self::noise(7),
            4 => Self::noise(4),
            _ => {
                let mut e = Self::air(2);
                e.encoder.spacing.id = id;
                e
            }
        }
    }
    pub fn noise(id: u8) -> Self {
        let mut e = Self::air(2);
        e.encoder.noise = id;
        e
    }
    pub fn vowel(id: u8) -> Self {
        let mut e = Self::air(2);
        e.encoder.vowel = id;
        e
    }
    pub fn cutoff(id: u8) -> Self {
        if id == 0 {
            return Self::predict(20);
        }
        let mut e = Self::power(2);
        e.encoder.power.cutoff = id;
        e
    }
    pub fn air(id: u8) -> Self {
        if id == 0 {
            return Self::guard(6);
        }
        let mut e = Self::power(2);
        e.encoder.power.air = id;
        e
    }
    pub fn guard(id: u8) -> Self {
        if id == 0 {
            return Self::predict(20);
        }
        let mut e = Self::power(2);
        e.encoder.power.guard = id;
        e
    }
    pub fn focus(mask: u8) -> Self {
        let mut e = Self::power(2);
        e.encoder.power.focus = mask;
        e
    }
    pub fn power(mask: u8) -> Self {
        let mut e = Self::predict(20);
        e.encoder.power.mask = mask;
        e
    }
    pub fn source(id: u8) -> Self {
        let mut e = Self::predict(20);
        e.encoder.source = id;
        e
    }
    pub fn predict(id: u8) -> Self {
        let mut e = Self::robust(12);
        e.encoder.predict = id;
        e
    }
    pub fn motion(id: u8) -> Self {
        let mut e = Self::robust(12);
        e.encoder.motion = id;
        e
    }
    pub fn prba(mask: u8) -> Self {
        let mut e = Self::robust(12);
        e.encoder.prba = mask;
        e
    }
    pub fn spectral(mask: u8) -> Self {
        let mut e = Self::robust(12);
        e.encoder.spectral = mask;
        e
    }
    pub fn bands(id: u8) -> Self {
        let mut e = Self::robust(12);
        e.encoder.robust.band_mode = id;
        e
    }
    pub fn robust(mask: u8) -> Self {
        let mut e = Self::contour(12);
        e.encoder.robust.mask = mask;
        e
    }
    pub fn contour(mask: u8) -> Self {
        let mut e = Self::mixed(1);
        e.contour = mask;
        e
    }
    pub fn mixed(mask: u8) -> Self {
        let mut encoder = Self::default();
        encoder.encoder.mixed = mask;
        encoder
    }
    pub fn encode(&mut self, current: &Samples, future: Option<&Samples>, flags: u8) -> Indices {
        self.encode_inner(current, future, flags, 0)
    }
    pub fn encode79(&mut self, current: &Samples, future: Option<&Samples>, refine: u8) -> Indices {
        self.encode_inner(current, future, 79, refine)
    }
    fn encode_inner(
        &mut self,
        current: &Samples,
        future: Option<&Samples>,
        flags: u8,
        refine: u8,
    ) -> Indices {
        let shift = if flags & 16 != 0 { 40 } else { 0 };
        let zeros = [0; 160];
        let upcoming = future.unwrap_or(&zeros);
        let mut aligned = [0; 160];
        aligned[..160 - shift].copy_from_slice(&current[shift..]);
        aligned[160 - shift..].copy_from_slice(&upcoming[..shift]);
        let original = current.map(f64::from);
        let current = &aligned;
        let mut x = [0.; 480];
        x[160..320].copy_from_slice(&current.map(f64::from));
        if let Some(prev) = self.encoder.previous {
            x[..160].copy_from_slice(&prev.map(f64::from));
        }
        x[320..480 - shift].copy_from_slice(&upcoming.map(f64::from)[shift..]);
        if shift > 0 && self.encoder.previous.is_none() {
            // The first 5 ms have no earlier output frame to carry them.
            // Preserve their influence in the left analysis context.
            x[160 - shift..160].copy_from_slice(&original[..shift]);
        }
        let dc = mean(&x[160..320]);
        for a in &mut x {
            *a -= dc;
        }
        let (pitch, strength) = half_rate_pitch(&x, self.pitch);
        let pitch = if self.contour & 28 != 0 {
            smooth_pitch(&x, pitch, self.pitch, strength, self.contour)
        } else {
            pitch
        };
        let (pitch, strength) = if self.path != 0 {
            pitch_path::track(&x, self.pitch, pitch, strength, self.path)
        } else {
            (pitch, strength)
        };
        #[cfg(feature = "pitch-trial-648")]
        let pitch = pitch.map(|hz| {
            let corrected = resolve_partial(&x, self.pitch, self.register, hz, strength);
            #[cfg(feature = "pitch-trial-649")]
            let corrected = recheck_partial(&x, self.pitch, self.register, corrected, strength);
            if strength > 0.68 {
                let center = self.register.get_or_insert(corrected);
                *center += 0.08 * (corrected - *center);
            }
            corrected
        });
        if self.gate.id != 0 {
            let (refine, blend) = self.gate.update(&x, self.pitch, pitch, strength);
            if self.gate.id <= 5 {
                self.drift = u8::from(refine);
                self.encoder.modulation.as_mut().unwrap().secondary_weight =
                    if blend { 0.3 } else { 0. };
            }
        }
        // Keep continuity and periodicity decisions independent of the local fit.
        self.pitch = pitch;
        let pitch = if self.drift != 0 {
            pitch.map(|f| phase::refine(&x, f, strength, self.drift))
        } else {
            pitch
        };
        // Consume once, including on an unpitched frame. The correction
        // must not feed back into either pitch tracker or a beam forecast.
        #[cfg(feature = "pitch-trial-650")]
        let pitch = match (self.adjacent.take(), pitch, self.register) {
            (Some(window), Some(hz), Some(center)) => {
                Some(reconcile_pitch(&x, window, hz, center))
            }
            (_, original, _) => original,
        };
        let mut ctx = Context {
            contour: self.contour,
            refine,
            flags,
            pitch,
            strength,
            x,
        };
        let search = refine & 1 != 0
            && pitch.is_none()
            && x[160..320].iter().map(|s| s * s).sum::<f64>() > 160. * 64. * 64.;
        if !search {
            return self
                .encoder
                .encode_with_context(current, SearchMode::Weighted, Some(&ctx));
        }
        let prior = self.encoder.history.clone();
        let mut choice =
            self.encoder
                .encode_with_context(current, SearchMode::Weighted, Some(&ctx));
        let reference = noise_bands(&x[160..320]);
        let mut score = grid_score(&self.encoder.history, &reference, prior.hz);
        for trial in [68., 82., 112., 132.] {
            let mut candidate = Encoder {
                history: prior.clone(),
                ..Encoder::default()
            };
            ctx.pitch = Some(trial);
            let indices = candidate.encode_with_context(current, SearchMode::Weighted, Some(&ctx));
            let value = grid_score(&candidate.history, &reference, prior.hz);
            if value < score {
                choice = indices;
                score = value;
                self.encoder.history = candidate.history;
            }
        }
        choice
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn spectrum(f: f64, t: f64) -> f64 {
        let a = 510. + 190. * (t * 4.2).sin();
        let b = 1500. + 510. * (t * 3.1).sin();
        let peak = |c: f64, w: f64| 1. / (1. + ((f - c) / w).powi(2));
        (0.04 + peak(a, 94.) + 0.65 * peak(b, 164.) + 0.45 * peak(2700., 185.)) / (1. + f / 1400.)
    }
    fn f0(t: f64) -> f64 {
        145. + 39. * (t * 6.8).sin() + 24. * (t * 14.1).cos()
    }
    fn glide() -> Vec<Samples> {
        let mut phase = 0.;
        let mut seed = 83u32;
        (0..160)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let hz = f0(t);
                    phase += hz * 2. * PI / 8000.;
                    let mut sum = 0.;
                    for k in 1..=(3700. / hz) as usize {
                        let f = hz * k as f64;
                        sum += spectrum(f, t) * (phase * k as f64 + 0.042 * (k * k) as f64).sin();
                    }
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed >> 16) as f64 / 32768. - 1.;
                    (sum * (3200. + 1700. * (17. * t).sin()) + 380. * noise) as i16
                })
            })
            .collect()
    }
    #[test]
    fn detail_pitch() {
        let frames = glide();
        let mut base = NextEncoder::track(7);
        let baseline: Vec<_> = frames
            .iter()
            .enumerate()
            .map(|(i, x)| base.encode79(x, frames.get(i + 1), 0))
            .collect();
        for id in 0..=5 {
            let mut e = NextEncoder::detail(id);
            let mut h = History::default();
            let mut change = 0;
            let mut weight = 0.;
            let mut err = 0.;
            let mut edge = 0.;
            for (i, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(i + 1), 0);
                assert_eq!(
                    Indices {
                        hoc: baseline[i].hoc,
                        ..v
                    },
                    baseline[i]
                );
                assert!(
                    v.hoc
                        .iter()
                        .zip(baseline[i].hoc)
                        .filter(|(a, b)| **a != *b)
                        .count()
                        <= 1
                );
                if id == 0 {
                    assert_eq!(v, baseline[i]);
                }
                assert!(v.protect().is_some());
                h.update(v);
                change += usize::from(v != baseline[i]);
                let t = (i as f64 + 0.5) * 0.02;
                let mut z: Vector = (1..=h.log.len())
                    .map(|k| spectrum(k as f64 * h.hz, t).log2())
                    .collect();
                center(&mut z);
                let mut prev = 0.;
                for (k, (&a, &y)) in z.iter().zip(&h.log).enumerate() {
                    let w = 0.15 + (0.5 * a).exp2();
                    let d = a - y;
                    weight += w;
                    err += w * d * d;
                    if k > 0 {
                        edge += w * (d - prev).powi(2);
                    }
                    prev = d;
                }
            }
            eprintln!(
                "detail {id}: {change} changes, RMS error {:.4} dB, slope error {:.4} dB",
                6.0206 * (err / weight).sqrt(),
                6.0206 * (edge / weight).sqrt()
            );
        }
    }
    #[test]
    fn gentle_pitch() {
        let frames = glide();
        let mut base = NextEncoder::consensus(4);
        let baseline: Vec<_> = frames
            .iter()
            .enumerate()
            .map(|(i, x)| base.encode79(x, frames.get(i + 1), 0))
            .collect();
        let mut codes = vec![];
        for id in 0..=5 {
            let mut e = NextEncoder::gentle(id);
            let mut error = 0.;
            let mut changed = 0;
            for (i, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(i + 1), 0);
                if id == 0 {
                    assert_eq!(v, baseline[i]);
                }
                if id == 1 {
                    codes.push(v.pitch);
                }
                if id == 2 {
                    assert_eq!(v.pitch, baseline[i].pitch);
                }
                if id == 3 {
                    assert_eq!(v.pitch, codes[i]);
                }
                assert!(v.protect().is_some());
                changed += usize::from(v != baseline[i]);
                error += (pitch_center(v.pitch).unwrap() / f0((i as f64 + 0.5) * 0.02) - 1.).abs();
            }
            eprintln!(
                "gentle {id}: changed {changed}, pitch MAPE {:.4}%",
                100. * error / 160.
            );
            assert!(error / 160. < 0.005);
        }
    }
    #[test]
    fn consensus_pitch() {
        let frames = glide();
        let mut base = NextEncoder::track(7);
        let baseline: Vec<_> = frames
            .iter()
            .enumerate()
            .map(|(i, x)| base.encode79(x, frames.get(i + 1), 0))
            .collect();
        for id in 0..=6 {
            let mut e = NextEncoder::consensus(id);
            let mut error = 0.;
            let mut changed = 0;
            for (i, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(i + 1), 0);
                if id == 0 {
                    assert_eq!(v, baseline[i]);
                }
                if id == 3 {
                    assert_eq!(v.pitch, baseline[i].pitch);
                }
                assert!(v.protect().is_some());
                changed += usize::from(v.pitch != baseline[i].pitch);
                error += (pitch_center(v.pitch).unwrap() / f0((i as f64 + 0.5) * 0.02) - 1.).abs();
            }
            eprintln!(
                "consensus {id}: changed {changed}, pitch MAPE {:.4}%",
                100. * error / 160.
            );
            assert!(error / 160. < 0.005);
        }
    }
    #[test]
    fn drift_pitch() {
        let data = glide();
        let mut base = NextEncoder::track(7);
        let original: Vec<_> = data
            .iter()
            .enumerate()
            .map(|(i, s)| base.encode79(s, data.get(i + 1), 0))
            .collect();
        for id in 0..=5 {
            let mut tx = NextEncoder::drift(id);
            let mut total = 0.;
            let mut continuous = 0.;
            let mut changed = 0;
            for (i, s) in data.iter().enumerate() {
                let v = tx.encode79(s, data.get(i + 1), 0);
                if id == 0 {
                    assert_eq!(v, original[i]);
                }
                changed += usize::from(v.pitch != original[i].pitch);
                let actual = f0((i as f64 + 0.5) * 0.02);
                total += (pitch_center(v.pitch).unwrap() / actual - 1.).abs();
                continuous += (tx.pitch.unwrap() / actual - 1.).abs();
                assert!(v.protect().is_some());
            }
            eprintln!(
                "drift {id} changes {changed}, pitch MAPE {:.4}%, continuous start {:.4}%",
                total * 100. / 160.,
                continuous * 100. / 160.
            );
            assert!(total / 160. < 0.025);
        }
    }
    #[test]
    fn spectral_trials() {
        let data = glide();
        let mut scores = Vec::new();
        for refine in [0, 2] {
            let mut enc = NextEncoder::default();
            let mut logerror = 0.;
            let mut linear = 0.;
            let mut n = 0;
            for (j, x) in data.iter().enumerate() {
                let v = enc.encode79(x, data.get(j + 1), refine);
                let h = &enc.encoder.history;
                let t = (j as f64 + 0.5) * 0.02;
                let mut expected: Vector = (1..=h.log.len())
                    .map(|k| spectrum(h.hz * k as f64, t).log2())
                    .collect();
                center(&mut expected);
                let norm = |x: &[f64]| x.iter().map(|v| (2. * v).exp2()).sum::<f64>().sqrt();
                let a = norm(&expected);
                let b = norm(&h.log);
                for (&x, &y) in expected.iter().zip(&h.log) {
                    linear += (x.exp2() / a - y.exp2() / b).powi(2);
                    logerror += ((x - y) * 20. * 2f64.log10()).powi(2);
                    n += 1;
                }
                assert_eq!(Indices::recover(&v.protect().unwrap()), Some(v));
            }
            eprintln!(
                "refine={refine} norm amplitude distance {:.5}, unweighted log RMS {:.5} dB",
                (linear / data.len() as f64).sqrt(),
                (logerror / n as f64).sqrt()
            );
            scores.push(linear);
        }
        assert!(scores.iter().all(|v| v.is_finite()));
    }
    #[test]
    fn robust_glide() {
        let data = glide();
        for mode in [0, 1, 2, 3, 4, 8, 15] {
            let mut enc = NextEncoder::robust(mode);
            let mut alt = History::default();
            let mut errors = [0.; 2];
            let mut weights = [0.; 2];
            let mut count = 0;
            let mut pitch_error = 0.;
            let mut mismatches = 0;
            for (j, x) in data.iter().enumerate() {
                let v = enc.encode79(x, data.get(j + 1), 0);
                alt.update_mode(v, 66);
                if mode & 2 != 0 {
                    assert_eq!(alt.log, enc.encoder.robust.alternate.log);
                }
                let original = &enc.encoder.history;
                mismatches += usize::from(original.log.len() != alt.log.len());
                let t = (j as f64 + 0.5) * 0.02;
                pitch_error += (original.hz / f0(t) - 1.).abs();
                for (k, h) in [original, &alt].into_iter().enumerate() {
                    let mut target: Vector = (1..=h.log.len())
                        .map(|i| spectrum(i as f64 * h.hz, t).log2())
                        .collect();
                    center(&mut target);
                    for (a, b) in target.iter().zip(&h.log) {
                        let w = 0.2 + 0.5 * (a * 0.5).exp2();
                        errors[k] += w * ((a - b) * 20. * 2f64.log10()).powi(2);
                        weights[k] += w;
                    }
                    assert!(h.g.is_finite());
                }
                count += 1;
            }
            let a = (errors[0] / weights[0]).sqrt();
            let b = (errors[1] / weights[1]).sqrt();
            eprintln!(
                "mask {mode}: pitch {:.4}%, inconsistent counts {mismatches}/{count}, primary {a:.4} dB, alternate {b:.4} dB",
                pitch_error * 100. / count as f64
            );
            assert!(a.is_finite() && b.is_finite());
        }
    }
    #[test]
    fn contour_pitch() {
        let data = glide();
        for mode in [0, 4, 8, 12, 16] {
            let mut enc = NextEncoder::contour(mode);
            let mut total = 0.;
            let mut misses = 0;
            for (j, x) in data.iter().enumerate() {
                let v = enc.encode79(x, data.get(j + 1), 0);
                let err = (pitch_center(v.pitch).unwrap() / f0((j as f64 + 0.5) * 0.02) - 1.).abs();
                total += err;
                if err > 0.15 {
                    misses += 1;
                }
            }
            eprintln!(
                "contour {mode} pitch MAPE {:.4}% misses {misses}",
                100. * total / data.len() as f64
            );
            assert!(total / (data.len() as f64) < 0.08);
        }
    }
    #[test]
    fn contour_gain() {
        let mut ctx = Context {
            pitch: None,
            strength: 0.,
            x: [0.; 480],
            refine: 0,
            flags: 79,
            contour: 0,
        };
        for i in 0..160 {
            let x = if i % 2 == 0 { 1. } else { -1. };
            ctx.x[160 + i] = x * 100.;
            ctx.x[320 + i] = x * 1200.;
        }
        let prior = 7.;
        let delta = 4.5;
        let plain = ctx.gain_choice(delta, prior);
        ctx.contour = 1;
        let anticipated = ctx.gain_choice(delta, prior);
        let excess = |i: u8| {
            let gain = PROFILE[1][i as usize] + 0.5 * prior;
            (delta + 0.5 * prior + 12f64.log2() - gain * 0.5 - PROFILE[1][31]).max(0.)
        };
        eprintln!(
            "overshoot {:.4} to {:.4} octaves",
            excess(plain),
            excess(anticipated)
        );
        assert!(excess(anticipated) < excess(plain));
    }
    #[test]
    fn centered_pitch() {
        let data = glide();
        let mut scores = Vec::new();
        for flags in [0, 1, 2, 3, 4, 7, 135, 255] {
            let mut enc = NextEncoder::default();
            let mut pitch_err = 0.;
            let mut spectral = 0.;
            let mut count = 0;
            let mut off = 0;
            let mut voice = 0;
            let mut total_weight = 0.;
            for (j, x) in data.iter().enumerate() {
                let v = enc.encode(x, data.get(j + 1), flags);
                let t = (j as f64 + 0.5) * 0.02;
                let freq = f0(t);
                let error = (pitch_center(v.pitch).unwrap() / freq - 1.).abs();
                pitch_err += error;
                off += usize::from(error > 0.15);
                voice += usize::from(voiced(v.voicing as usize, freq));
                count += 1;
                let h = &enc.encoder.history;
                let mut log: Vector = (1..=h.log.len())
                    .map(|k| spectrum(h.hz * k as f64, t).log2())
                    .collect();
                center(&mut log);
                for (&target, &got) in log.iter().zip(&h.log) {
                    let w = 0.2 + 0.5 * (target * 0.5).exp2();
                    spectral += w * ((got - target) * 20. * 2f64.log10()).powi(2);
                    total_weight += w;
                }
            }
            let mae = pitch_err * 100. / count as f64;
            let rms = (spectral / total_weight).sqrt();
            eprintln!(
                "flags {flags}: pitch MAPE {mae:.3}%, >15% misses {off}/{count}, voiced {voice}, spectral RMS {rms:.3} dB"
            );
            scores.push((mae, rms));
        }
        assert!(scores[1].0 < scores[0].0);
    }
    #[test]
    fn bypass_and_gaps() {
        let data = glide();
        let mut base = experimental::ExperimentalEncoder::default();
        let mut test = NextEncoder::default();
        for (i, x) in data.iter().take(8).enumerate() {
            assert_eq!(base.encode(x), test.encode(x, data.get(i + 1), 0));
        }
        for flags in 0..=7 {
            let mut fresh = NextEncoder::default();
            let mut decoder = Decoder::with_limiter();
            for _ in 0..3 {
                let v = fresh.encode(&[0; 160], None, flags);
                assert!(
                    decoder
                        .decode(v)
                        .unwrap()
                        .iter()
                        .all(|s| s.unsigned_abs() <= 2)
                );
            }
        }
    }
}

#[cfg(test)]
mod transition_tests {
    use super::*;
    fn fricatives() -> Vec<Samples> {
        let mut seed = 17u32;
        let mut prev = 0.;
        (0..100)
            .map(|_| {
                std::array::from_fn(|_| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let sample = (seed >> 16) as f64 / 32768. - 1.;
                    let value = (sample - 0.93 * prev) * 4500.;
                    prev = sample;
                    value as i16
                })
            })
            .collect()
    }
    #[test]
    fn grid_trials() {
        let data = fricatives();
        for option in 0..4 {
            let mut encoder = NextEncoder::default();
            let mut err = 0.;
            let mut unique = std::collections::HashSet::new();
            for (j, x) in data.iter().enumerate() {
                let v = encoder.encode79(x, data.get(j + 1), option);
                unique.insert(v.pitch);
                let h = &encoder.encoder.history;
                let mut bands = [0.; 12];
                for (j, band) in bands.iter_mut().enumerate() {
                    let omega = 2. * PI * (175. + 300. * j as f64) / 8000.;
                    *band = 1. + 0.93 * 0.93 - 2. * 0.93 * omega.cos();
                }
                normalize_bands(&mut bands);
                let mut decoded = [0.; 12];
                for (i, &l) in h.log.iter().enumerate() {
                    let p = (((i + 1) as f64 * h.hz - 175.) / 300.).clamp(0., 11.);
                    decoded[p.floor() as usize] += (2. * l).exp2() * (1. - p.fract());
                    decoded[p.ceil() as usize] += (2. * l).exp2() * p.fract();
                }
                normalize_bands(&mut decoded);
                for (a, b) in bands.into_iter().zip(decoded) {
                    err += (10. * ((a + 0.001) / (b + 0.001)).log10()).powi(2);
                }
            }
            eprintln!(
                "refine={option} known high-pass band log RMS {:.4} dB, {} spacings",
                (err / 1200.).sqrt(),
                unique.len()
            );
            assert!(err.is_finite());
        }
    }
    #[test]
    fn noise_envelope() {
        let data = fricatives();
        let mut scores = vec![];
        for flags in [7, 15, 71, 127, 135, 255] {
            let mut encoder = NextEncoder::default();
            let mut error = 0.;
            let mut n = 0;
            let mut unvoiced = 0;
            for (j, x) in data.iter().enumerate() {
                let v = encoder.encode(x, data.get(j + 1), flags);
                unvoiced += usize::from(PROFILE[0][v.voicing as usize] == 0.);
                let h = &encoder.encoder.history;
                let mut expected: Vector = (1..=h.log.len())
                    .map(|k| {
                        let f = h.hz * k as f64;
                        0.5 * (1. + 0.93 * 0.93 - 2. * 0.93 * (2. * PI * f / 8000.).cos()).log2()
                    })
                    .collect();
                center(&mut expected);
                for (&log, &target) in h.log.iter().zip(&expected) {
                    error += ((log - target) * 20. * 2f64.log10()).powi(2);
                    n += 1;
                }
            }
            let score = (error / n as f64).sqrt();
            eprintln!(
                "flags {flags}, fricative spectrum RMS {score:.3} dB, fully unvoiced {unvoiced}/100"
            );
            scores.push(score);
        }
        assert!(scores[1] < scores[0]);
    }
    fn level(x: &[i16]) -> f64 {
        (x.iter().map(|&s| (s as f64).powi(2)).sum::<f64>() / x.len() as f64).sqrt()
    }
    #[test]
    fn envelope_tracking() {
        let mut x = fricatives();
        for (j, frame) in x.iter_mut().enumerate() {
            for (i, s) in frame.iter_mut().enumerate() {
                let t = (i + j * 160) as f64 / 8000.;
                let amp = if (i + j * 160) % 701 < 235 { 1. } else { 0.18 };
                *s = (amp
                    * (f64::from(*s) * 0.25
                        + 5000. * (2. * PI * t * 150.).sin()
                        + 2400. * (2. * PI * t * 300.).sin())) as i16;
            }
        }
        for flags in [7, 15, 23, 39, 71, 127] {
            let mut encoder = NextEncoder::default();
            let mut decoder = Decoder::with_limiter();
            let mut delta = 0.;
            let mut n = 0;
            for (j, input) in x.iter().enumerate() {
                let v = encoder.encode(input, x.get(j + 1), flags);
                let y = decoder.decode_or_mute(Some(v));
                for (a, b) in input.as_chunks::<40>().0.iter().zip(y.as_chunks::<40>().0) {
                    let err = 20. * ((level(b) + 100.) / (level(a) + 100.)).log10();
                    delta += err * err;
                    n += 1;
                }
            }
            let rms = (delta / n as f64).sqrt();
            assert!(rms.is_finite());
            eprintln!("flags {flags}, 5 ms level RMSE {rms:.3} dB");
        }
    }
    #[test]
    fn mixed_excitation() {
        let mut x = fricatives();
        for (j, frame) in x.iter_mut().enumerate() {
            for (i, s) in frame.iter_mut().enumerate() {
                let t = (i + j * 160) as f64 / 8000.;
                *s = (f64::from(*s) * 0.42
                    + 5200. * (2. * PI * t * 125.).sin()
                    + 2600. * (2. * PI * t * 250.).sin()) as i16;
            }
        }
        for flags in [7, 71, 127] {
            let mut enc = NextEncoder::default();
            let mut lows = 0;
            let mut highs = 0;
            for (j, frame) in x.iter().enumerate() {
                let v = enc.encode(frame, x.get(j + 1), flags);
                lows += usize::from(voiced(v.voicing as usize, 125.));
                highs += usize::from(!voiced(v.voicing as usize, 3200.));
            }
            assert!(lows > 70 && highs > 70);
            eprintln!("flags {flags} voiced fundamental {lows}, unvoiced high band {highs}");
        }
    }
}

fn noise_bands(samples: &[f64]) -> [f64; 12] {
    let mut e = [0.; 12];
    for k in 1..=3 {
        let window: [f64; 160] =
            std::array::from_fn(|i| samples[i] * (PI * k as f64 * (i + 1) as f64 / 161.).sin());
        for j in 1..=72 {
            e[(j - 1) / 6] += energy(&window, 50. * j as f64);
        }
    }
    normalize_bands(&mut e);
    e
}
fn normalize_bands(bands: &mut [f64]) {
    let total = bands.iter().sum::<f64>().max(1e-12);
    for v in bands {
        *v /= total;
    }
}
fn grid_score(h: &History, target: &[f64; 12], last: f64) -> f64 {
    let mut bands = [0.; 12];
    for (i, x) in h.log.iter().enumerate() {
        let f = (i + 1) as f64 * h.hz;
        let p = (2. * x).exp2();
        let position = ((f - 175.) / 300.).clamp(0., 11.);
        bands[position.floor() as usize] += p * (1. - position.fract());
        bands[position.ceil() as usize] += p * position.fract();
    }
    normalize_bands(&mut bands);
    let mut err = 0.;
    for (&a, &b) in bands.iter().zip(target) {
        err += (0.03 + b.sqrt()) * ((a + 0.001).log2() - (b + 0.001).log2()).powi(2);
    }
    // Gentle preference for the previous spacing and for dense grids.
    err + 0.10 * (h.hz / last.max(65.)).log2().abs() + 0.05 * (h.hz / 100.).powi(2)
}

// Nearby overlapping correlation peaks provide a second check on abrupt
// octave changes without looking beyond the frame already buffered.
fn smooth_pitch(
    x: &[f64; 480],
    pitch: Option<f64>,
    previous: Option<f64>,
    strength: f64,
    mask: u8,
) -> Option<f64> {
    let mut hz = pitch?;
    if mask & 4 != 0 {
        let mut left = [0.; 480];
        let mut right = [0.; 480];
        left[64..].copy_from_slice(&x[..416]);
        right[..416].copy_from_slice(&x[64..]);
        if let (Some(a), Some(b)) = (estimate(&left, previous).0, estimate(&right, None).0)
            && (a / b).log2().abs() < 0.16
        {
            let midpoint = (a * b).sqrt();
            let jump = (hz / midpoint).log2().abs();
            if jump < 0.18 {
                hz = hz.powf(0.6) * midpoint.powf(0.4);
            } else if strength < 0.75 && (jump - 1.).abs() < 0.16 {
                hz = midpoint;
            }
        }
    }
    if mask & 8 != 0 {
        let frame: [f64; 221] =
            std::array::from_fn(|i| x[130 + i] * (0.54 - 0.46 * (2. * PI * i as f64 / 220.).cos()));
        let nh = ((3400. / hz).floor() as usize).min(16);
        let mut best = 0.;
        let mut selected = hz;
        for step in -3..=3 {
            let f = hz * 2f64.powf(step as f64 / 180.);
            let score = (1..=nh)
                .map(|j| energy(&frame, j as f64 * f).sqrt())
                .sum::<f64>()
                * (1. - 0.00065 * (step * step) as f64);
            if score > best {
                best = score;
                selected = f;
            }
        }
        hz = selected;
    }
    if mask & 16 != 0
        && let Some(last) = previous
    {
        let jump = (hz / last).log2();
        if jump.abs() < 0.20 {
            hz = last * 2f64.powf(jump * (0.55 + 0.25 * strength));
        }
    }
    Some(hz)
}
impl Context {
    pub fn gain_choice(&self, delta: f64, prior: f64) -> u8 {
        let rms = |samples: &[f64]| {
            let dc = mean(samples);
            (samples.iter().map(|x| (x - dc).powi(2)).sum::<f64>() / samples.len() as f64 + 1.)
                .sqrt()
        };
        let now = rms(&self.x[160..320]);
        let next = rms(&self.x[320..]);
        let previous = rms(&self.x[..160]);
        let mut target = delta + 0.5 * prior;
        if self.contour & 2 != 0 {
            let correction = 0.5
                * ((next / now).log2().clamp(-1.5, 1.5) + (previous / now).log2().clamp(-1.5, 1.5));
            target += 0.36 * correction;
        }
        if self.contour & 32 != 0 {
            // Attenuate the contour by 6 dB to avoid ceiling saturation
            // at the expense of lower decoded level.
            target -= 1.;
        }
        let expected = target + (next / now).log2().clamp(-4., 4.);
        best(32, |j| {
            let g = PROFILE[1][j] + 0.5 * prior;
            let mut cost = (g - target).powi(2);
            if self.contour & 1 != 0 && next > 2. && now > 2. {
                let residual = expected - 0.5 * g;
                let overflow = residual - residual.clamp(PROFILE[1][0], PROFILE[1][31]);
                cost += 0.7 * overflow.clamp(-4., 4.).powi(2);
            }
            cost
        }) as u8
    }
}

impl Context {
    // Compare energy on the harmonic comb with energy half a period
    // to either side in frequency. Aperiodic spectra should average out.
    pub(super) fn harmonic_scores(&self, fallback: f64) -> [f64; 8] {
        let f0 = self.pitch.unwrap_or(fallback);
        let radius = (11000. / f0).clamp(100., 155.) as usize;
        let mut window = vec![0.; 2 * radius];
        for (j, v) in window.iter_mut().enumerate() {
            let w = 0.5 - 0.5 * (PI * j as f64 / radius as f64).cos();
            *v = w * self.x[240 + j - radius];
        }
        let mut centers = [0.; 8];
        let mut edges = [0.; 8];
        for k in 1..=(3990. / f0) as usize {
            let f = f0 * k as f64;
            let j = (f / 500.) as usize;
            centers[j] += energy(&window, f);
            edges[j] +=
                0.5 * (energy(&window, f - 0.5 * f0) + energy(&window, (f + 0.5 * f0).min(3999.)));
        }
        std::array::from_fn(|i| {
            let ratio = (centers[i] + 1.) / (edges[i] + 1.);
            ((ratio.log2() - 0.20) / 2.85).clamp(0., 1.)
        })
    }
}

#[cfg(test)]
mod harmonic_tests {
    use super::*;
    #[test]
    fn phase_trajectory() {
        let x = speech_surrogate();
        let mut air = NextEncoder::air(2);
        let baseline: Vec<_> = x
            .iter()
            .enumerate()
            .map(|(j, s)| air.encode79(s, x.get(j + 1), 0))
            .collect();
        for id in 0..=4 {
            let mut tx = NextEncoder::phase(id);
            let mut changes = 0;
            let mut wrong = 0;
            for (j, s) in x.iter().enumerate() {
                let v = tx.encode79(s, x.get(j + 1), 0);
                if id == 0 {
                    assert_eq!(v, baseline[j]);
                }
                assert_eq!(v.pitch, baseline[j].pitch);
                assert!(v.protect().is_some());
                changes += usize::from(v.voicing != baseline[j].voicing);
                let cutoff = [0., 500., 1000., 2000., 3000., 4000.][(j / 8) % 6];
                for b in 0..8 {
                    let f = b as f64 * 500. + 250.;
                    wrong += usize::from(voiced(v.voicing as usize, f) != (f < cutoff));
                }
            }
            eprintln!("phase {id}: {changes} changes, {wrong}/768 wrong bands");
            assert!(wrong <= 34);
            if id == 1 {
                assert!(wrong <= 28);
            }
        }
    }
    fn speech_surrogate() -> Vec<Samples> {
        let mut seed = 35u32;
        let mut prior = 0.;
        let mut phase = 0.;
        (0..96)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (160 * j + i) as f64 / 8000.;
                    let hz = 140. + 30. * (t * 4.7).sin();
                    phase += 2. * PI * hz / 8000.;
                    let cutoff = [0., 500., 1000., 2000., 3000., 4000.][(j / 8) % 6];
                    let mut tonal = 0.;
                    for k in 1..=(cutoff / hz) as usize {
                        let f = k as f64 * hz;
                        let formant = 1. / (1. + ((f - 650.) / 180.).powi(2))
                            + 0.6 / (1. + ((f - 1800.) / 280.).powi(2));
                        tonal +=
                            (0.14 + formant) * (phase * k as f64 + 0.42 * (k * k) as f64).sin();
                    }
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = seed as f64 / 2147483648. - 1.;
                    let s =
                        3200. * tonal + (1100. + 750. * (t * 13.).sin()) * (noise - 0.8 * prior);
                    prior = noise;
                    s as i16
                })
            })
            .collect()
    }
    #[test]
    fn compare() {
        let x = speech_surrogate();
        let mut base = NextEncoder::robust(4);
        let original: Vec<_> = x
            .iter()
            .enumerate()
            .map(|(j, s)| base.encode79(s, x.get(j + 1), 0))
            .collect();
        for mask in [0, 1, 2, 4, 8, 15] {
            let mut enc = NextEncoder::harmonic(mask);
            let mut changes = 0;
            let mut switched = 0;
            let mut prev = None;
            let mut low = 0;
            let mut hiss = 0;
            for (j, s) in x.iter().enumerate() {
                let v = enc.encode79(s, x.get(j + 1), 0);
                assert_eq!(
                    Indices {
                        voicing: v.voicing,
                        ..original[j]
                    },
                    v
                );
                changes += usize::from(v.voicing != original[j].voicing);
                if j % 8 > 0 && prev != Some(v.voicing) {
                    switched += 1;
                }
                prev = Some(v.voicing);
                if (j / 8) % 6 == 0 {
                    hiss += usize::from(!voiced(v.voicing as usize, 150.));
                } else {
                    low += usize::from(voiced(v.voicing as usize, 150.));
                }
            }
            if mask == 0 {
                assert_eq!(changes, 0);
            }
            assert!(low >= 50 && hiss >= 12);
            eprintln!(
                "mask {mask} voicing changes {changes}, interior switches {switched}, tonal low {low}/80, hiss low unvoiced {hiss}/16"
            );
        }
    }
}

#[cfg(test)]
mod low_voice_tests {
    use super::*;

    #[test]
    fn low_vowels_cross_the_wire_floor_without_losing_voicing() {
        for hz in [58., 60., 62., 64., 65., 70., 90., 130.] {
            let x = std::array::from_fn(|i| {
                let phase = i as f64 * 2. * PI * hz / 8000.;
                (1..=10).map(|k| 1500. * (k as f64 * phase).sin()).sum()
            });
            let (f, strength) = half_rate_pitch(&x, None);
            assert!((f.unwrap() - hz).abs() < 0.5);
            assert!(strength > 0.7);
            if hz >= 65. {
                assert_eq!((f, strength), estimate(&x, None));
            }
        }
    }

    #[test]
    fn no_new_pitch_for_silence_hum_or_noise() {
        let mut state = 7_u32;
        for x in [
            [0.; 480],
            std::array::from_fn(|i| 5000. * (i as f64 * 2. * PI * 60. / 8000.).sin()),
            std::array::from_fn(|_| {
                state = state.wrapping_mul(1664525).wrapping_add(1013904223);
                f64::from(state as i32) / 1e6
            }),
        ] {
            assert_eq!(half_rate_pitch(&x, None), (None, 0.));
        }
    }
}

#[cfg(test)]
mod pitch_trial_647 {
    use super::*;

    #[test]
    fn strong_pitch_can_jump_an_octave_without_being_halved() {
        for frequency in [160., 220., 280., 340., 380.] {
            let samples = std::array::from_fn(|i| {
                let phase = 2. * PI * frequency * i as f64 / 8000.;
                1600. * (phase.sin() + 0.6 * (2. * phase).sin())
            });
            let (pitch, _) =
                estimate_with_continuity::<false, true>(&samples, Some(frequency / 2.));
            assert!((pitch.unwrap() / frequency - 1.).abs() < 0.025);
        }
    }
}

#[cfg(all(test, feature = "pitch-trial-648"))]
mod pitch_trial_648 {
    use super::*;

    #[test]
    fn recover_a_weak_octave_error_without_flattening_a_strong_jump() {
        let x = std::array::from_fn(|i| 2000. * (2. * PI * i as f64 / 50.).sin());
        let check = |strength| resolve_partial(&x, Some(160.), Some(160.), 320., strength);
        assert_eq!(check(0.5), 160.);
        assert_eq!(check(1.), 320.);
        assert_eq!(resolve_partial(&[0.; 480], Some(160.), None, 320., 0.5), 320.);
    }

    #[test]
    fn a_high_onset_can_recover_from_a_subharmonic() {
        let x = std::array::from_fn(|i| 2000. * (2. * PI * i as f64 / 32.).sin());
        assert_eq!(resolve_partial(&x, None, Some(250.), 125., 0.6), 250.);
        assert_eq!(resolve_partial(&x, Some(125.), Some(250.), 250., 0.6), 250.);
    }
}

#[cfg(all(test, feature = "pitch-trial-649"))]
mod pitch_trial_649 {
    use super::*;

    #[test]
    fn only_reconsider_weak_unsupported_partials_in_a_low_register() {
        let low = std::array::from_fn(|i| 2000. * (2. * PI * i as f64 / 64.).sin());
        let high = std::array::from_fn(|i| 2000. * (2. * PI * i as f64 / 25.).sin());
        let check = |x, prior, center, strength| {
            recheck_partial(x, prior, center, 320., strength)
        };
        assert_eq!(check(&low, None, Some(125.), 0.3), 125.);
        assert_eq!(check(&low, None, None, 0.3), 320.);
        assert_eq!(check(&low, None, Some(125.), 0.8), 320.);
        assert_eq!(check(&low, Some(315.), Some(125.), 0.3), 320.);
        assert_eq!(check(&low, None, Some(180.), 0.3), 320.);
        assert_eq!(check(&high, None, Some(125.), 0.3), 320.);
        assert_eq!(check(&[0.; 480], None, Some(125.), 0.3), 320.);
    }
}

#[cfg(all(test, feature = "pitch-trial-650"))]
mod pitch_trial_650 {
    use super::*;

    #[test]
    fn distinguish_a_false_octave_from_a_real_high_note() {
        let wave = |period: f64| std::array::from_fn(|i| 1000. * (2. * PI * i as f64 / period).sin());
        let mut notes = [Some(125.); 5];
        notes[2] = Some(250.);
        let low = wave(64.);
        assert_eq!(reconcile_pitch(&low, notes, 250., 125.), 125.);
        assert_eq!(reconcile_pitch(&wave(32.), notes, 250., 125.), 250.);
        assert_eq!(reconcile_pitch(&low, notes, 250., 190.), 250.);
        notes[2] = None;
        assert_eq!(reconcile_pitch(&low, notes, 250., 125.), 250.);
    }
}
