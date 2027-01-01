#![forbid(unsafe_code)]
//! Mobile speech models. See rust/README.md for calibration details.
use independent_speech::{
    pcm::{Analyzer, Model, Samples, Synth},
    voice::{Indices, gain, pitch_center, pitch_index},
};
use std::f64::consts::{PI, SQRT_2};
use std::sync::LazyLock;

type Vector = Vec<f64>;
mod measured;
static PROFILE: LazyLock<Vec<Vector>> = LazyLock::new(measured::half);
fn bank(k: usize) -> &'static [Vector] {
    let a = [49, 561, 689, 721, 737, 753, 761];
    &PROFILE[a[k]..a[k + 1]]
}
fn blocks(n: usize) -> [usize; 4] {
    std::array::from_fn(|j| PROFILE[n - 8][j] as usize)
}
fn mean(x: &[f64]) -> f64 {
    x.iter().sum::<f64>() / x.len() as f64
}
fn center(x: &mut [f64]) {
    let m = mean(x);
    for v in x {
        *v -= m
    }
}
fn kcos(i: usize, k: usize, n: usize) -> f64 {
    (PI * (i as f64 + 0.5) * k as f64 / n as f64).cos()
}
fn dct(v: &[f64]) -> Vector {
    (0..v.len())
        .map(|k| {
            v.iter()
                .enumerate()
                .map(|(i, x)| x * kcos(i, k, v.len()))
                .sum::<f64>()
                / v.len() as f64
        })
        .collect()
}
fn inverse(v: &[f64]) -> Vector {
    (0..v.len())
        .map(|i| {
            v[0] + 2.
                * v.iter()
                    .enumerate()
                    .skip(1)
                    .map(|(k, x)| x * kcos(i, k, v.len()))
                    .sum::<f64>()
        })
        .collect()
}
fn best(n: usize, score: impl Fn(usize) -> f64) -> usize {
    (0..n)
        .min_by(|&a, &b| score(a).total_cmp(&score(b)))
        .unwrap()
}
fn nearest(k: usize, x: &[f64]) -> usize {
    let choices = bank(k);
    best(choices.len(), |i| {
        choices[i].iter().zip(x).map(|(a, b)| (a - b).powi(2)).sum()
    })
}
fn quantize(residual: &[f64]) -> (u16, u8, [u8; 4]) {
    let mut start = 0;
    let mut pairs = [0.; 8];
    let mut hoc = [0; 4];
    for (j, n) in blocks(residual.len()).into_iter().enumerate() {
        let c = dct(&residual[start..start + n]);
        pairs[2 * j] = c[0] + SQRT_2 * c[1];
        pairs[2 * j + 1] = c[0] - SQRT_2 * c[1];
        hoc[j] = nearest(j + 2, &c[2..]) as u8;
        start += n;
    }
    let r = dct(&pairs);
    (nearest(0, &r[1..4]) as u16, nearest(1, &r[4..]) as u8, hoc)
}
fn expand(v: Indices, n: usize) -> Vector {
    let mut r = [0.; 8];
    r[1..4].copy_from_slice(&bank(0)[v.prba13 as usize]);
    r[4..].copy_from_slice(&bank(1)[v.prba47 as usize]);
    let pairs = inverse(&r);
    let mut x = Vec::with_capacity(n);
    for (j, m) in blocks(n).into_iter().enumerate() {
        let mut c = vec![0.; m];
        c[0] = (pairs[j * 2] + pairs[j * 2 + 1]) * 0.5;
        c[1] = (pairs[j * 2] - pairs[j * 2 + 1]) / (2. * SQRT_2);
        for (slot, &value) in c[2..].iter_mut().zip(&bank(j + 2)[v.hoc[j] as usize]) {
            *slot = value;
        }
        x.extend(inverse(&c));
    }
    center(&mut x);
    x
}
fn shape(p: u8) -> (f64, usize) {
    let hz = pitch_center(p).unwrap();
    (hz, ((0.4627 * 8000. / hz).floor() as usize).clamp(10, 56))
}
#[derive(Default, Clone)]
struct History {
    probe: u8,
    g: f64,
    hz: f64,
    log: Vector,
}
impl History {
    fn prediction_mode(&self, hz: f64, n: usize, mask: u8) -> Vector {
        if self.log.is_empty() {
            return vec![0.; n];
        }
        let last = self.log.len() - 1;
        let mut x: Vector = (1..=n)
            .map(|j| {
                let at = if mask & 2 == 0 && self.probe != 4 {
                    j as f64 * hz / self.hz - 1.
                } else {
                    j as f64 * self.log.len() as f64 / n as f64 - 1.
                };
                let at = at.clamp(0., last as f64);
                let lo = at.floor() as usize;
                probe::rho(self.probe)
                    * (self.log[lo] + at.fract() * (self.log[at.ceil() as usize] - self.log[lo]))
            })
            .collect();
        center(&mut x);
        x
    }
    fn update(&mut self, v: Indices) {
        self.update_mode(v, 0)
    }
    fn update_mode(&mut self, v: Indices, mask: u8) {
        let (hz, n) = probe::grid(v.pitch, mask, self.probe);
        let mut x = expand(v, n);
        for (z, p) in x.iter_mut().zip(self.prediction_mode(hz, n, mask)) {
            *z += p;
        }
        self.log = x;
        self.g = self.g * probe::gain_rho(self.probe) + PROFILE[1][v.gain as usize];
        self.hz = hz;
    }
}
fn voiced(code: usize, frequency: f64) -> bool {
    let band = ((frequency / 500.).floor() as usize).min(7);
    (PROFILE[0][code] as u8) & (128 >> band) != 0
}
#[derive(Default)]
pub struct Encoder {
    history: History,
    analysis: Analyzer,
    previous: Option<Samples>,
    prior_shape: Vector,
    robust: robust::Tracker,
    spectral: u8,
    prba: u8,
    motion: u8,
    listener: Option<Box<listen::Search>>,
    modulation: Option<Box<modulation::Tracker>>,
    predict: u8,
    power: power::Tracker,
    source: u8,
    phase: u8,
    detail: Option<Box<detail::Search>>,
    vowel: u8,
    center_mode: u8,
    joint: u8,
    measured: joint::Cache,
    noise: u8,
    spacing: noise::Spacing,
    preview: sequence::Search,
    broad: History,
    secondary: History,
    mixed: u8,
}
// Estimate energy and one-period prediction error in each 500 Hz band.
// The per-band weighting follows the form of US8359197B2 equation 3.
fn band_scores(
    input: &Samples,
    previous: Option<Samples>,
    hz: f64,
    global: f64,
) -> [(f64, f64); 8] {
    let Some(previous) = previous else {
        return [(1., global); 8];
    };
    let mut energy = [0.; 8];
    let mut error = [0.; 8];
    let lag = 8000. / hz;
    let at = |j: usize| {
        if j < 160 {
            previous[j] as f64
        } else {
            input[j - 160] as f64
        }
    };
    let mut a = [0.; 160];
    let mut d = [0.; 160];
    for j in 0..160 {
        let p = (160 + j) as f64 - lag;
        let delayed = at(p.floor() as usize) * (1. - p.fract()) + at(p.ceil() as usize) * p.fract();
        let w = 0.5 - 0.5 * (2. * PI * j as f64 / 160.).cos();
        a[j] = input[j] as f64 * w;
        d[j] = a[j] - delayed * w;
    }
    for k in 1..=80 {
        let (sn, cs) = (2. * PI * k as f64 / 160.).sin_cos();
        let (mut re, mut im, mut er, mut ei) = (0., 0., 0., 0.);
        for j in 0..160 {
            (re, im) = (a[j] + cs * re - sn * im, sn * re + cs * im);
            (er, ei) = (d[j] + cs * er - sn * ei, sn * er + cs * ei);
        }
        energy[(k - 1) / 10] += re * re + im * im;
        error[(k - 1) / 10] += er * er + ei * ei;
    }
    std::array::from_fn(|j| {
        let ratio = (error[j] + 1.) / (0.55 * energy[j] + 1.);
        let local = (0.5 * (1. - ratio.log2())).clamp(0., 1.);
        (
            energy[j],
            if global == 0. {
                0.
            } else {
                0.75 * local + 0.25 * global
            },
        )
    })
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum SearchMode {
    Original,
    Weighted,
    Onset,
    Voicing,
}
impl Encoder {
    pub fn encode(&mut self, input: &Samples) -> Indices {
        self.encode_mode(input, SearchMode::Original)
    }
    fn encode_mode(&mut self, input: &Samples, mode: SearchMode) -> Indices {
        self.encode_with_context(input, mode, None)
    }
    fn encode_with_context(
        &mut self,
        input: &Samples,
        mode: SearchMode,
        context: Option<&next::Context>,
    ) -> Indices {
        let experimental = mode != SearchMode::Original;
        let onset = matches!(mode, SearchMode::Onset | SearchMode::Voicing);
        let mut model = self.analysis.analyze(input);
        if let Some(ctx) = context.filter(|c| c.flags & 1 != 0) {
            model.pitch_hz = ctx.pitch.map(|x| x as f32);
            model.voiced_power = ctx.strength as f32;
        }
        let start = if onset {
            experimental::onset_start(input)
        } else {
            0
        };
        let periodic = if start > 0 {
            experimental::onset_pitch(&input[start..])
        } else {
            None
        };
        let late_window = mode == SearchMode::Onset && start > 0 && periodic.is_none();
        if periodic.is_some() {
            model.voiced_power = 0.9;
        }
        let id = self.history.probe;
        let unvoiced = match id {
            10 => 75.,
            11 => 125.,
            _ => 100.,
        };
        let pitch = pitch_index(model.pitch_hz.unwrap_or(unvoiced) as f64).unwrap();
        let options = self.robust.mask;
        let pitch = if options & 1 != 0 {
            robust::pitch(model.pitch_hz.unwrap_or(100.) as f64, pitch)
        } else {
            pitch
        };
        let mask = self.mixed;
        let analyze_grid = |pitch| {
            let (hz, n) = probe::grid(pitch, mask, id);
            let mut mags = Vector::new();
            for k in 1..=n {
                let step = 2. * PI * k as f64 * hz / 8000.;
                let (mut re, mut im) = (0., 0.);
                let (mut late_re, mut late_im) = (0., 0.);
                for (j, &sample) in input.iter().enumerate() {
                    let w = 0.5 - 0.5 * (2. * PI * j as f64 / 160.).cos();
                    let (s, c) = (step * j as f64).sin_cos();
                    re += w * sample as f64 * c;
                    im += w * sample as f64 * s;
                    if late_window && j >= start {
                        let a =
                            (PI * (j - start) as f64 / (160 - start) as f64).sin() * sample as f64;
                        late_re += a * c;
                        late_im += a * s;
                    }
                }
                let full = re.hypot(im) / 40.;
                let magnitude = if late_window {
                    let late = late_re.hypot(late_im) * PI / (160 - start) as f64;
                    (0.2 * full * full + 0.8 * late * late).sqrt()
                } else {
                    full
                };
                mags.push(magnitude.max(0.125));
            }
            if let Some(ctx) = context.filter(|c| c.flags & (2 | 8) != 0) {
                ctx.improve_mags(hz, &mut mags);
            }

            mags
        };
        let cache_context = context.filter(|ctx| {
            self.joint != 0
                && ctx.flags == 79
                && mode == SearchMode::Weighted
                && self.spectral == 0
                && self.phase == 0
                && self.robust.harmonic == 0
                && self.noise == 0
                && self.spacing.id == 0
        });
        let reused = cache_context.and_then(|c| {
            let (hz, n) = probe::grid(pitch, mask, id);
            self.measured.find(c, input, hz, n, self.joint)
        });
        let mut mags = if let Some(m) = &reused {
            m.magnitudes.clone()
        } else {
            analyze_grid(pitch)
        };
        let mut pitch = pitch;
        let selected = if self.spectral != 0 {
            let result = spectral::select(
                self,
                pitch,
                model.pitch_hz.map(f64::from),
                &mags,
                input,
                analyze_grid,
            );
            pitch = result.0.pitch;
            mags = result.1;
            Some(result.0)
        } else {
            None
        };
        let (hz, n) = probe::grid(pitch, mask, id);
        let previous = self.previous.replace(*input);
        let bands = if let Some(m) = &reused {
            m.bands
        } else if let Some(ctx) = context.filter(|c| c.flags & (4 | 64) != 0) {
            ctx.voicing(hz, model.voiced_power as f64)
        } else {
            let bands = band_scores(input, previous, hz, model.voiced_power as f64);
            if periodic.is_some() {
                bands.map(|(energy, p)| (energy, p.max(0.85)))
            } else {
                bands
            }
        };
        let bias = if model.pitch_hz.is_none() {
            0.
        } else {
            match mask & 132 {
                4 => 0.12,
                128 => -0.12,
                _ => 0.,
            }
        };
        let voicing = best(32, |i| {
            bands
                .iter()
                .enumerate()
                .map(|(j, &(energy, prob))| {
                    let decision = if voiced(i, 500. * j as f64 + 250.) {
                        1.
                    } else {
                        0.
                    };
                    energy * (decision - (prob + bias).clamp(0., 1.)).powi(2)
                })
                .sum()
        }) as u8;
        let bands = if let Some(ctx) = context.filter(|_| self.robust.harmonic & 1 != 0) {
            let scores = ctx.harmonic_scores(hz);
            std::array::from_fn(|i| (bands[i].0, bands[i].1 * 0.64 + scores[i] * 0.36))
        } else {
            bands
        };
        let bands = if let Some(ctx) = context.filter(|_| self.phase != 0) {
            phase::adjust(self.phase, ctx, bands)
        } else {
            bands
        };
        let mut uncached = None;
        let measured = if reused.is_some() {
            reused
        } else if let Some(ctx) = context.filter(|_| self.joint != 0) {
            let fitted = joint::fit(ctx, hz, n, self.joint >= 4);
            if cache_context.is_some() {
                Some(self.measured.insert(joint::Measured::new(
                    ctx, input, hz, self.joint, &mags, bands, fitted,
                )))
            } else {
                uncached = Some(fitted);
                None
            }
        } else {
            None
        };
        let joint = measured.as_ref().map(|m| &m.fit).or(uncached.as_ref());
        let bands =
            if let (Some(fit), Some(ctx)) = (joint.as_ref().filter(|_| self.joint >= 8), context) {
                fit.period(self.joint, bands, ctx)
            } else if let Some(fit) = joint
                .as_ref()
                .filter(|_| matches!(self.joint, 3 | 4 | 6 | 7) && model.pitch_hz.is_some())
            {
                std::array::from_fn(|i| {
                    let p = if self.joint == 7 {
                        fit.blend_voice(i, bands[i].1)
                    } else {
                        0.58 * bands[i].1 + 0.42 * fit.voicing[i]
                    };
                    (bands[i].0, p)
                })
            } else {
                bands
            };
        let voicing = if options & 4 != 0 {
            self.robust
                .voice(&bands, hz, &mags, model.voiced_power as f64)
        } else {
            voicing
        };
        let (hz, n) = if let Some(ctx) = context.filter(|_| self.spacing.id != 0 && voicing == 16) {
            (pitch, mags) = self
                .spacing
                .choose(pitch, mags, &self.history, ctx, analyze_grid);
            shape(pitch)
        } else if let Some(ctx) = context.filter(|_| self.noise != 0 && voicing == 16) {
            (pitch, mags) =
                noise::select(self.noise, pitch, mags, &self.history, ctx, analyze_grid);
            shape(pitch)
        } else {
            (hz, n)
        };
        self.spacing.previous_noise = voicing == 16;
        if let Some(fit) = joint.as_ref().filter(|_| !matches!(self.joint, 3 | 6)) {
            fit.apply(&mut mags, self.joint);
        }
        if mask & 24 != 0 {
            for (j, m) in mags.iter_mut().enumerate() {
                if !voiced(voicing as usize, (j + 1) as f64 * hz) {
                    *m /= mixed::noise_scale(hz, mask);
                }
            }
        }
        if matches!(id, 14 | 15) {
            let factor = 10f64.powf(if id == 14 { -0.15 } else { 0.15 });
            for (i, m) in mags.iter_mut().enumerate() {
                if !voiced(voicing as usize, (i + 1) as f64 * hz) {
                    *m *= factor;
                }
            }
        }
        let delta =
            gain(&mags, self.history.g).unwrap().1 + (0.5 - probe::gain_rho(id)) * self.history.g;
        let mut x: Vector = mags.iter().map(|m| m.log2()).collect();
        center(&mut x);
        let input_shape = if self.predict & 16 != 0 {
            predict::rms(&x)
        } else {
            1.
        };
        if let Some(ctx) = context.filter(|_| self.center_mode != 0) {
            vowel::stabilize(self.center_mode, &mut x, hz, voicing, ctx);
        }
        if let Some(ctx) = context.filter(|_| self.vowel != 0) {
            vowel::adjust(self.vowel, &mut x, hz, voicing, ctx);
        }
        if let Some(ctx) = context.filter(|_| self.source != 0) {
            source::adjust(self.source, &mut x, hz, ctx);
        }
        if self.preview.capture
            && let Some(ctx) = context
        {
            self.preview.save(&mags, &x, pitch, voicing, ctx);
        }
        if self.predict & 15 != 0 {
            predict::adjust(
                self.predict & 15,
                &mut x,
                hz,
                &self.history,
                &mut self.broad,
            );
        }
        if let Some(ctx) = context.filter(|_| self.motion != 0) {
            let last = std::mem::replace(&mut self.prior_shape, x.clone());
            motion::target(self.motion, &mut x, hz, &last, &self.history, ctx);
        }
        if context.is_some_and(|c| c.flags & 128 != 0) {
            let last = std::mem::replace(&mut self.prior_shape, x.clone());
            next::track_shape(&mut x, hz, &last, &self.history);
        }
        for (z, p) in x.iter_mut().zip(self.history.prediction_mode(hz, n, mask)) {
            *z -= p;
        }
        if matches!(id, 21 | 22) {
            for z in &mut x {
                *z *= if id == 21 { 0.85 } else { 1.15 };
            }
        }
        let (prba13, prba47, hoc) = quantize(&x);
        let mut v = Indices {
            pitch,
            voicing,
            gain: 0,
            prba13,
            prba47,
            hoc,
        };
        if let Some(selected) = selected {
            v = Indices {
                voicing,
                ..selected
            };
            if self.spectral & 2 != 0 {
                self.secondary.update_mode(v, 2);
            }
        } else if experimental {
            experimental::refine(&mut v, &x, &mags);
        }
        if context.is_some_and(|c| c.refine & 2 != 0) {
            experimental::rerank(&mut v, &x, &mags);
        }
        if options & 2 != 0 {
            self.robust.spectrum(&mut v, &x, &mags);
        }
        if self.prba != 0 {
            prba::select(self, &mut v, &x, &mags, context);
        }
        if let Some(ctx) = context.filter(|_| self.power.mask != 0) {
            self.power.search(&mut v, &x, &mags, &self.history, ctx);
        }
        if self.preview.id != 0 && !self.preview.future.is_empty() {
            self.preview.select(&mut v, &self.history, &x, &mags);
        }
        if let (Some(tracker), Some(ctx)) = (&mut self.modulation, context) {
            let target = (model.rms as f64 * 32768.).max(0.125);
            tracker.measured_input = measured.as_ref().map(|m| m.input_energy);
            tracker.select(&mut v, &x, &mags, &self.history, ctx, |rms| {
                let adjustment = (target / rms).log2() - 0.5 * self.history.g - delta;
                let correction = predict::normalization(input_shape, rms);
                self.robust.preview_gain(delta + correction, adjustment)
            });
        }
        // Estimate output RMS from the reconstructed shape and compensate
        // quantization-induced level bias before selecting the nearest gain.
        let mut reconstructed = expand(v, n);
        for (z, p) in reconstructed
            .iter_mut()
            .zip(self.history.prediction_mode(hz, n, mask))
        {
            *z += p;
        }
        if mask & 24 != 0 {
            for (j, x) in reconstructed.iter_mut().enumerate() {
                if !voiced(voicing as usize, (j + 1) as f64 * hz) {
                    *x += mixed::noise_scale(hz, mask).log2();
                }
            }
        }
        let shape_rms =
            (reconstructed.iter().map(|x| (2. * x).exp2()).sum::<f64>() / (2. * n as f64)).sqrt();
        let target = (model.rms as f64 * 32768.).max(0.125);
        let target = if let Some(ctx) = context.filter(|c| c.flags & 32 != 0) {
            ctx.gain_target(target, &self.history)
        } else {
            target
        };
        let adjustment = (target / shape_rms).log2() - probe::gain_rho(id) * self.history.g - delta;
        let weight = match mask & 33 {
            1 => 0.,
            32 => 0.5,
            _ => 1.,
        };
        let corrected = delta + weight * adjustment.clamp(-3., 3.);
        v.gain = best(32, |i| (PROFILE[1][i] - corrected).abs()) as u8;
        if let Some(c) = context.filter(|c| c.contour & 35 != 0) {
            v.gain = c.gain_choice(delta, self.history.g);
        }
        if options & 8 != 0 && id != 23 {
            let correction = if self.predict & 16 != 0 {
                predict::normalization(input_shape, shape_rms)
            } else {
                0.
            };
            v.gain = self.robust.gain(delta + correction, adjustment);
        }
        if self.power.mask != 0 {
            self.power.finish(&mut v, shape_rms, self.history.g);
        }
        if options & 2 != 0 {
            self.robust.alternate.update_mode(v, 66);
        }
        if let Some(listener) = self.listener.as_mut() {
            let old = v;
            v = listener.pick(input, v, &x, &mags);
            self.robust.commit_gain(old.gain, v.gain);
        }
        self.history.update_mode(v, self.mixed);
        if let Some(search) = self.detail.as_mut() {
            v = search.choose(v, &mags);
        }
        probe::post(v, id)
    }
}
#[derive(Default)]
pub struct Decoder {
    history: History,
    synth: Synth,
    output_db: f64,
    soft_limit: bool,
    mixed: u8,
    lost: u8,
}
fn soft_peak(x: f32) -> f32 {
    const KNEE: f64 = 0.85;
    const RANGE: f64 = 0.999 - KNEE;
    if x.abs() <= KNEE as f32 {
        return x;
    }
    let z = (f64::from(x.abs()) - KNEE) / RANGE;
    (KNEE + RANGE * (z / z.hypot(1.))).copysign(f64::from(x)) as f32
}
impl Decoder {
    pub fn mixed(mask: u8) -> Self {
        Self {
            mixed: mask,
            ..Self::with_limiter()
        }
    }
    pub fn with_limiter() -> Self {
        Self {
            soft_limit: true,
            ..Self::default()
        }
    }

    pub fn set_output_db(&mut self, db: f64) -> bool {
        if !(-60.0..=36.0).contains(&db) {
            return false;
        }
        self.output_db = db;
        true
    }
    pub fn decode_or_mute(&mut self, v: Option<Indices>) -> Samples {
        if let Some(x) = v.and_then(|v| self.decode(v)) {
            return x;
        }
        self.synth = Synth::default();
        self.lost = self.lost.saturating_add(1);
        if self.lost >= 3 {
            self.history = History::default();
        }
        [0; 160]
    }

    pub fn decode(&mut self, v: Indices) -> Option<Samples> {
        v.bits()?;
        self.lost = 0;
        self.history.update_mode(v, self.mixed);
        let h = &self.history;
        let mut m = Model {
            pitch_hz: Some(h.hz as f32),
            periodicity: 0.,
            voiced_power: 0.,
            rms: 0.,
            harmonics: [0.; 66],
            noise: [0.; 40],
        };
        let scale =
            10f64.powf(self.output_db / 20.) * h.g.exp2() / ((h.log.len() as f64).sqrt() * 32768.);
        let amplitudes = (self.mixed != 0).then(|| mixed::magnitudes(h, v, self.mixed));
        for (j, x) in h.log.iter().enumerate() {
            let freq = (j + 1) as f64 * h.hz;
            let amp = (scale * amplitudes.as_ref().map_or_else(|| x.exp2(), |z| z[j])) as f32;
            if voiced(v.voicing as usize, freq) {
                m.harmonics[j] = amp;
            } else {
                if self.mixed & 4 != 0 {
                    mixed::spread(&mut m.noise, freq, h.hz, amp);
                    continue;
                }
                let b = ((freq / 100.) as usize).min(39);
                m.noise[b] = m.noise[b].hypot(amp);
            }
        }
        Some(if self.soft_limit {
            self.synth.render_mapped(&m, soft_peak)
        } else {
            self.synth.render(&m)
        })
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn transforms() {
        for n in 2..=17 {
            let v: Vector = (1..=n).map(|x| (x as f64).sin()).collect();
            for (a, b) in inverse(&dct(&v)).iter().zip(v) {
                assert!((a - b).abs() < 1e-10);
            }
        }
    }
    #[test]
    fn spans() {
        for n in 10..=56 {
            assert_eq!(blocks(n).iter().sum::<usize>(), n);
        }
        let mut decoder = Decoder::default();
        for i in 0..512 {
            let v = Indices {
                pitch: (i % 120) as u8,
                voicing: (i % 32) as u8,
                gain: (i % 32) as u8,
                prba13: i,
                prba47: (i % 128) as u8,
                hoc: [
                    (i % 32) as u8,
                    (i % 16) as u8,
                    (i % 16) as u8,
                    (i % 8) as u8,
                ],
            };
            assert!(decoder.decode(v).is_some());
        }
    }
    #[test]
    fn speech_loop() {
        let mut enc = Encoder::default();
        let mut dec = Decoder::default();
        for i in 0..100 {
            let x = std::array::from_fn(|j| {
                let a = 2. * PI * 125. * (j + 160 * i) as f64 / 8000.;
                (6000. * a.sin() + 3000. * (a * 2.).sin() + 2000. * (a * 3.).sin()) as i16
            });
            let v = enc.encode(&x);
            let y = dec
                .decode(Indices::recover(&v.protect().unwrap()).unwrap())
                .unwrap();
            assert_eq!(enc.history.log, dec.history.log);
            if i == 99 {
                let rms = (y.iter().map(|&x| (x as f64).powi(2)).sum::<f64>() / 160.).sqrt();
                eprintln!("indices={v:?} rms={rms} clipped={}", dec.synth.clipped);
                assert!(rms > 100.);
            }
        }
    }
}

#[cfg(test)]
mod recovery_tests {
    use super::*;
    #[test]
    fn reserved_and_level() {
        let mut decoder = Decoder::default();
        assert!(!decoder.set_output_db(f64::NAN));
        assert!(!decoder.set_output_db(37.));
        assert!(decoder.set_output_db(6.));
        let mut v = Indices {
            pitch: 60,
            voicing: 1,
            gain: 30,
            prba13: 0,
            prba47: 0,
            hoc: [0; 4],
        };
        let first = decoder.decode_or_mute(Some(v));
        assert!(first.iter().any(|&x| x != 0));
        for pitch in 120..=127 {
            v.pitch = pitch;
            assert_eq!(decoder.decode_or_mute(Some(v)), [0; 160]);
        }
        v.pitch = 60;
        assert_eq!(decoder.decode_or_mute(Some(v)), first);
    }
}

pub mod experimental;

#[cfg(test)]
mod peak_tests {
    use super::*;
    #[test]
    fn knee() {
        let mut previous = 0.;
        for i in 0..100000 {
            let x = i as f32 / 10000.;
            let y = soft_peak(x);
            assert!(y >= previous && y <= 0.99901);
            assert_eq!(soft_peak(-x), -y);
            if x <= 0.85 {
                assert_eq!(x, y)
            }
            previous = y;
        }
    }
    #[test]
    fn clean_and_overloaded() {
        let mut a = Decoder::default();
        let mut b = Decoder::with_limiter();
        a.set_output_db(5.5);
        b.set_output_db(5.5);
        let mut low = 0;
        let mut high = 0;
        for i in 0..32 {
            let v = Indices {
                pitch: 70,
                voicing: 0,
                gain: i,
                prba13: 100,
                prba47: 20,
                hoc: [1, 2, 3, 4],
            };
            for (x, y) in a.decode(v).unwrap().into_iter().zip(b.decode(v).unwrap()) {
                if x.unsigned_abs() < 27852 {
                    assert_eq!(x, y);
                    low += 1;
                }
                if x == i16::MIN || x == i16::MAX {
                    high += 1;
                }
                assert!(y.unsigned_abs() <= 32736);
            }
        }
        assert!(low > 0 && high > 0);
        eprintln!("+5.5 dB: {low} samples below knee unchanged, {high} full-scale clips prevented");
    }
}

pub mod level;
pub mod next;
pub mod receive;

mod mixed;

mod bands;
mod detail;
mod guard;
pub mod horizon;
mod joint;
mod listen;
mod modulation;
mod motion;
mod noise;
mod phase;
mod pitch_path;
mod power;
mod prba;
mod predict;
mod robust;
pub mod sequence;
mod source;
mod spectral;
mod vowel;

pub mod probe;

pub mod alias;
pub mod dstar_tx;
pub mod dstar_rx;

#[cfg(feature = "p25-rust")]
pub mod p25;
