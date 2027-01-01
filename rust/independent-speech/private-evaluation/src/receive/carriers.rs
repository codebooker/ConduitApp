//! Receive-only continuous-phase synthesis with separate treatment of pitch breaks.
use super::*;
mod epochs;
pub(super) fn epoch_trial(id: u8) -> bool {
    epochs::index(id).is_some()
}
use std::f64::consts::{LN_2, TAU};
pub(super) struct Carriers {
    pub(super) profile: u16,
    low_register: f64,
    hz: f64,
    phase: f64,
    amp: [f64; 56],
    offset: [f64; 56],
    voice: [f64; 56],
    tail: [f64; 120],
    rng: u32,
    noise_synth: Synth,
    contour: Contour,
    star_gain: f64,
    bank: Bank,
    breath: Bank,
    scatter: [f64; 56],
    epochs: Option<Box<epochs::Epochs>>,
}
impl Default for Carriers {
    fn default() -> Self {
        Self {
            hz: 0.,
            profile: 0,
            low_register: 0.,
            phase: 0.,
            amp: [0.; 56],
            offset: [0.; 56],
            voice: [0.; 56],
            tail: [0.; 120],
            rng: 74543,
            noise_synth: Synth::default(),
            contour: Contour::default(),
            star_gain: 1.,
            bank: Bank::default(),
            breath: Bank::independent(),
            scatter: [0.; 56],
            epochs: None,
        }
    }
}
fn wrap(x: f64) -> f64 {
    (x + PI).rem_euclid(TAU) - PI
}
// Even log-magnitude spectrum. The odd sine series of its low-order
// cepstrum approximates the minimum-phase vocal-tract response.
pub(super) fn tract(log: &[f64]) -> [f64; 56] {
    let n = log.len();
    let mut angles = [0.; 56];
    for k in 1..n.min(17) {
        let coefficient = -2.
            * LN_2
            * log
                .iter()
                .enumerate()
                .map(|(i, x)| x * kcos(i, k, n))
                .sum::<f64>()
            / n as f64;
        for (i, v) in angles[..n].iter_mut().enumerate() {
            *v += coefficient * (PI * (i as f64 + 0.5) * k as f64 / n as f64).sin();
        }
    }
    angles
}
pub(super) fn spectral_trial(id: u8) -> bool {
    matches!(id,84..=86|88..=92|118..=126|203..=205|215)
}
// Relative harmonic gain applied after prediction and before excitation.
// Normalize the frame in the power domain. Do not change predictor history.
fn spectral_response(h: &History, v: Indices, spectral: u8) -> [f64; 56] {
    let n = h.log.len();
    let hz = h.hz;
    let mut contrast = [1.; 56];
    if spectral != 0 {
        let peak = h.log.iter().copied().fold(f64::NEG_INFINITY, f64::max);
        let sum_power = h.log.iter().map(|x| (2. * (x - peak)).exp2()).sum::<f64>();
        // Estimate spectral tilt from the normalized lag-one autocorrelation.
        let rho = (h
            .log
            .iter()
            .enumerate()
            .map(|(i, x)| (2. * (x - peak)).exp2() * (TAU * hz * (i + 1) as f64 / 8000.).cos())
            .sum::<f64>()
            / sum_power)
            .clamp(0., 0.98);
        let mut energy = 0.;
        let mut adjusted = 0.;
        for i in 0..n {
            let f = hz * (i + 1) as f64;
            let power = (2. * (h.log[i] - peak)).exp2();
            // Protect the fundamental. Raise contrast progressively above it.
            let high = ((f - 350.) / 350.).clamp(0., 1.);
            let gain = (0.19 * (6.02 * (h.log[i] - peak) + 11.)).clamp(-5.5, 1.5);
            let delta = 6.02 * (h.log[i] - peak);
            let flat = 10.
                * ((1. + rho * rho - 2. * rho * (TAU * f / 8000.).cos()) / (1. - rho * rho))
                    .log10();
            let rms = 10. * (n as f64 / sum_power).log10();
            let radius = (950. / hz).round() as usize;
            let local = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
            let detail = 6.02 * (h.log[i] - local);
            let gain = match spectral {
                84..=86 => ((delta + flat + rms) * 0.25).clamp(-6., 1.6),
                88..=90 => 0.28 * detail.clamp(-18., 12.) + 0.55 * gain,
                118..=126 | 91 | 92 => {
                    ((delta + flat + rms) * 0.23 + 0.12 * detail).clamp(-6., 2.5)
                }
                _ => gain,
            };
            let filter = match spectral {
                84 | 88 | 91 | 118..=120 => high * 0.75,
                86 | 90 => high * 1.25,
                124..=126 => high * (0.48 + 0.42 * ((hz - 105.) / 90.).clamp(0., 1.)),
                204 => high * 0.65,
                205 => high * 1.3,
                215 if !voiced(v.voicing as usize, f) => high * 0.4,
                _ => high,
            };
            let shelf = if (118..=126).contains(&spectral) {
                let brightness = ((f - 1200.) / 1300.).clamp(0., 1.);
                let amount = match spectral {
                    118 | 121 | 124 => 0.75,
                    119 | 122 | 125 => 1.45,
                    _ => 2.2,
                };
                amount * brightness
            } else {
                0.
            };
            contrast[i] = 10f64.powf((gain * filter + shelf) / 20.);
            energy += power;
            adjusted += power * contrast[i] * contrast[i];
        }
        let normalize = (energy / adjusted).sqrt();
        for x in &mut contrast[..n] {
            *x *= normalize;
        }
    }
    contrast
}

impl Carriers {
    fn random(&mut self) -> f64 {
        self.rng = self.rng.wrapping_mul(1664525).wrapping_add(1013904223);
        TAU * (self.rng as f64 / 4294967296. - 0.5)
    }
    pub(super) fn render(&mut self, h: &History, v: Indices, scale: f64, id: u8) -> Samples {
        // Optional voicing trial for a few masks whose measured edges
        // appear to fall between the profile's 500 Hz boundaries.
        let adjusted = id == 223;
        let epoch = epochs::index(if adjusted { 199 } else { id });
        let id = match epoch {
            Some(kind) if epochs::timing(kind) || epochs::clarity(kind) => 84,
            Some(195 | 196 | 199 | 201 | 218) => 84,
            Some(207 | 208 | 221) => 91,
            Some(211..=214) => 85,
            Some(48..) => 84,
            Some(_) => 85,
            _ => id,
        };
        let spectral = if spectral_trial(id) { id } else { 0 };
        let id = if spectral > 0 { 99 } else { id };
        let timbre = if (68..=81).contains(&id) { id } else { 0 };
        let id = if timbre != 0 { 156 } else { id };
        let decay = if matches!(
            id,
            116 | 117 | 135 | 140 | 150 | 156 | 165 | 166 | 173 | 180 | 187 | 190
        ) {
            id
        } else {
            0
        };
        let id = if decay != 0 { 99 } else { id };
        let timing = if matches!(id,60..=62|65|66|82|83|93|94|97..=99|102|103|217|226|227) {
            id
        } else {
            0
        };
        let rx = if timing != 0 { 131 } else { id };
        let pulse = matches!(rx,112..=153|192..=202);
        let mode = if pulse { 249 } else { id };
        let transition = if mode >= 216 { 163 } else { mode };
        let trial = if mode >= 163 { 96 } else { mode };
        let control = if trial >= 56 { 48 } else { trial };
        let id = if control >= 32 { 25 } else { control };
        let n = h.log.len();
        let hz = h.hz;
        let hybrid = id >= 24;
        let natural = hybrid || id & 1 != 0;
        let mut model = Model {
            pitch_hz: Some(hz as f32),
            periodicity: 0.,
            voiced_power: 0.,
            rms: 0.,
            harmonics: [0.; 66],
            noise: [0.; 40],
        };
        let diffuse = id & 2 != 0;
        let focus = id & 4 != 0;
        let angles = if natural { tract(&h.log) } else { [0.; 56] };
        let mut amplitude = [0.; 56];
        let mut voiced_share = [0.; 56];
        let mut target = [0.; 56];
        let mut noise = [0.; 280];
        let threshold = if matches!(mode, 236..=238) {
            0.35
        } else {
            0.18
        };
        // Estimate register from voiced frames only. A brief pitch dip in
        // a higher voice shouldn't change its timbre. No lookahead.
        let low_weight = if matches!(self.profile, 652..=654) && voiced(v.voicing as usize, 350.) {
            let evidence = ((155. - hz) / 55.).clamp(0., 1.);
            self.low_register += 0.105 * (evidence - self.low_register);
            ((self.low_register - 0.54) / 0.26).clamp(0., 1.)
                * ((145. - hz) / 40.).clamp(0., 1.)
        } else {
            0.
        };
        let reset = self.hz == 0. || (hz / self.hz).log2().abs() > threshold;
        let contrast = spectral_response(h, v, spectral);
        // Weight local peak contrast by the voicing and high-band energy
        // of the decoded frame. Treble-dominant consonants retain the shelf.
        let vowel = if self.profile >= 400 && voiced(v.voicing as usize, 350.) {
            let mut top = 0.;
            let mut power = 1e-14;
            for (i, x) in h.log.iter().enumerate() {
                let p = (2. * x).exp2();
                power += p;
                if hz * (i + 1) as f64 >= 1750. {
                    top += p;
                }
            }
            let voiced = if self.amp[0] > 0. { 1. } else { 0.38 };
            voiced * (1.2 - 2.4 * top / power).clamp(0., 1.)
        } else {
            0.
        };
        let edge = if self.profile >= 390 {
            Some(self.edge(h, if self.profile >= 407 { 234 } else { 244 }))
        } else {
            match epoch {
                Some(e) if epochs::timing(e) && e != 241 => Some(self.edge(h, e)),
                _ => None,
            }
        };
        // Use decoded high-band energy as a continuous estimate of consonant
        // strength. This avoids switching gain with the binary voicing flags.
        let bright = if matches!(epoch, Some(229 | 231 | 243)) {
            let mut top = 0.;
            let mut sum = 1e-14;
            for (i, x) in h.log.iter().enumerate() {
                let p = (2. * x).exp2();
                sum += p;
                if (i + 1) as f64 * hz > 1750. {
                    top += p;
                }
            }
            ((top / sum - 0.07) * 1.75).clamp(0., 1.)
        } else {
            0.
        };
        for i in 0..n {
            let k = (i + 1) as f64;
            let f = hz * k;
            let u = ((f - 500.) / 2600.).clamp(0., 1.);
            let mut a = scale * h.log[i].exp2();
            if hybrid {
                let radius = (350. / hz).round() as usize;
                let neighborhood = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
                let residual = (h.log[i] - neighborhood).clamp(-1.5, 1.5);
                if focus {
                    a *= (0.98 + 0.21 * u) * (-0.11 * residual).exp2();
                }
            } else if focus {
                let radius = (280. / hz).round() as usize;
                let broad = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
                a *= (0.92 + 0.32 * u) * (0.09 * (h.log[i] - broad).clamp(-1., 1.)).exp2();
            }
            let is_voiced = if adjusted {
                match v.voicing {
                    3 => true,
                    5 => !(1000. ..1250.).contains(&f),
                    6 => !(1500. ..1750.).contains(&f),
                    7 => !(2500. ..2750.).contains(&f),
                    11 => f < 1500. || f >= 3250.,
                    13 | 15 => f < 1500.,
                    17 => f < 500.,
                    _ => voiced(v.voicing as usize, f),
                }
            } else {
                voiced(v.voicing as usize, f)
            };
            if control >= 40 {
                a *= match control {
                    44 => 0.97 + 0.20 * u,
                    45 | 48..=51 if !is_voiced => 0.92,
                    52..=55 if !is_voiced => 0.85,
                    46 => 0.92 + 0.25 * u,
                    47 => 0.92 + 0.25 * u,
                    _ => 1.,
                };
            }
            // Soften the voiced midrange. Optional consonant shelves apply only
            // to the nonperiodic portion of each frame.
            if trial >= 56 {
                let mid = (1. - ((f - 1550.) / 1050.).abs()).max(0.);
                let gain = if trial >= 104 {
                    let radius = (420. / hz).round() as usize;
                    let local = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
                    let detail = (h.log[i] - local).clamp(-1.5, 1.5);
                    let vowel_cut = if is_voiced { -0.18 * mid } else { 0. };
                    let contour = match trial {
                        104 => 0.05 * detail,
                        109 => 0.04 * detail + if !is_voiced { 0.18 * (u - 0.4) } else { 0. },
                        110 => {
                            0.04 * detail
                                + if !voiced(v.voicing as usize, 350.) {
                                    0.13 * u
                                } else {
                                    0.
                                }
                        }
                        _ => {
                            0.04 * detail
                                + if !is_voiced {
                                    0.13 * (u - 0.6)
                                } else {
                                    -0.12 * mid
                                }
                        }
                    };
                    vowel_cut + contour
                } else if is_voiced {
                    -0.25 * mid
                } else {
                    0.
                };
                a *= gain.exp2();
            }
            // Gently lower upper voiced energy relative to the lower formants.
            if transition >= 163 && is_voiced {
                let shelf = ((f - 1850.) / 600.).clamp(0., 1.);
                let low = ((1250. - f) / 420.).clamp(0., 1.);
                let gain = match transition {
                    163 | 171 => 0.32,
                    178 | 186 => 0.33 + 0.05 * low,
                    _ => 0.35 + 0.20 * low,
                };
                a *= 10f64.powf((gain - 0.95 * shelf) / 20.);
            }
            // Local contrast on voiced formants and a gentle consonant tilt.
            if pulse && (rx == 146 || rx >= 192) {
                let radius = (500. / hz).round() as usize;
                let local = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
                let detail = (h.log[i] - local).clamp(-1.5, 1.5);
                let gain = match rx {
                    146 if is_voiced => 0.09 * detail - 0.12 * u,
                    146 => 0.,
                    _ if is_voiced => 0.065 * detail - 0.08 * u,
                    _ => -0.12 + 0.22 * u,
                };
                a *= gain.exp2();
            }
            a *= contrast[i];
            if (334..=337).contains(&self.profile) {
                let brightness = ((f - 1600.) / 1300.).clamp(0., 1.);
                let lift = if self.profile >= 336 { 2.6 } else { 1.55 };
                a *= 10f64.powf(lift * brightness / 20.);
            }
            if self.profile == 390 && self.amp[i] > 0. && is_voiced {
                let change = (a / (self.amp[i] + 1e-10)).log2();
                a *= (0.085 * change).clamp(-0.36, 0.36).exp2();
            }
            if self.profile >= 400 && vowel > 0. {
                let high = ((f - 1150.) / 950.).clamp(0., 1.);
                let radius = (620. / hz).round() as usize;
                let smooth = mean(&h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)]);
                let delta = (6.02 * (h.log[i] - smooth)).clamp(-15., 9.);
                let (boost, drop) = match self.profile {
                    404 => (0.28, 2.45),
                    431 => (0.23, 2.48),
                    646 => (0., 0.8),
                    651..=654 => (0.06, 1.35),
                    407.. => (0.16, 2.75),
                    _ => (0.18, 2.1),
                };
                let tilt = ((f - 400.) / 900.).clamp(0., 1.);
                a *= 10f64.powf(vowel * (boost * delta * tilt - drop * high) / 20.);
            }
            // Lower-pitched vowels have a weak fundamental relative to their first formant.
            if self.profile >= 419 {
                let low = ((185. - hz) / 65.).clamp(0., 1.);
                let central =
                    ((f - 480.) / 400.).clamp(0., 1.) * ((1800. - f) / 450.).clamp(0., 1.);
                let (fund, cut) = (1.4, 0.45);
                a *= 10f64.powf(low * vowel * (if i == 0 { fund } else { -cut * central }) / 20.);
            }
            if let Some(ref gain) = edge {
                let g = gain[((f / 400.) as usize).min(9)];
                if self.profile >= 427 {
                    // Reduce transient overshoot in noise-dominated frames.
                    let amount = match self.profile {
                        646 | 651..=654 => 0.,
                        _ => 0.25 + 0.5 * vowel,
                    };
                    a *= 1. + amount * (g - 1.);
                } else {
                    a *= g;
                }
            }
            if let Some(k @ (209 | 222 | 229 | 231 | 243)) = epoch {
                let high = ((f - 1700.) / 1600.).clamp(0., 1.);
                let mid = ((f - 260.) / 350.).clamp(0., 1.) * ((1750. - f) / 450.).clamp(0., 1.);
                let amount = match k {
                    209 => 2. * high,
                    222 => 1.85 * high,
                    243 => (1.3 + 1.25 * bright) * high - mid * 0.4,
                    _ => (1.1 + 1.6 * bright) * high - (0.25 + 0.55 * bright) * mid,
                };
                a *= 10f64.powf(amount / 20.);
            }
            // Reduce low-mid masking without attenuating the fundamental.
            if matches!(self.profile, 651..=654) {
                let mid = ((f - 350.) / 240.).clamp(0., 1.)
                    * ((1280. - f) / 400.).clamp(0., 1.);
                a *= 10f64.powf(-0.85 * mid / 20.);
            }
            if low_weight > 0. && vowel > 0. {
                // Recover the lowest fundamental while preserving nearby
                // formant peaks and easing the high shelf on deep vowels.
                let base = if i == 0 {
                    ((138. - hz) / 42.).clamp(0., 1.)
                } else {
                    0.
                };
                let body = ((f - 245.) / 110.).clamp(0., 1.)
                    * ((940. - f) / 185.).clamp(0., 1.);
                let top = ((f - 1900.) / 1100.).clamp(0., 1.);
                let local = mean(&h.log[i.saturating_sub(2)..(i + 3).min(n)]);
                let detail = (h.log[i] - local).clamp(-2., 1.);
                let gain = 1.5 * base - 0.55 * body - 0.7 * top + 0.26 * detail;
                a *= 10f64.powf(low_weight * vowel * gain / 20.);
            }
            let mut w = if is_voiced { 1. } else { 0. };
            if hybrid {
                if diffuse {
                    w *= 1. - 0.09 * u;
                }
            } else if diffuse {
                if !reset {
                    w = 0.84 * w + 0.16 * self.voice[i];
                }
                w *= 1. - 0.12 * u;
            }
            if trial >= 56 {
                w *= 1. - 0.025 * u * u;
            }
            // Diffuse only newly voiced or restarted carriers. Sustained
            // harmonics retain their phase and power on the following frames.
            if transition >= 171 && (reset || self.amp[i] == 0.) {
                let (low, upper) = match transition {
                    171 => (0.015, 0.15),
                    178 | 186 => (0.01, 0.075),
                    _ => (0.01, 0.16),
                };
                w *= 1. - if f > 950. { upper } else { low };
            }
            // The transfer fraction is a share of power, so the coherent
            // and diffuse carriers below use complementary square roots.
            if mode >= 228 {
                let new = reset || self.amp[i] == 0.;
                let mid = f > 900. && f < 2300.;
                let upper = f > 950.;
                let diffuse = match mode {
                    228 if mid => 0.02,
                    230 if mid && new => 0.20,
                    232 | 237 | 249 if new => {
                        if upper {
                            0.13
                        } else {
                            0.012
                        }
                    }
                    233 | 238 | 250 if upper => {
                        if new {
                            0.14
                        } else {
                            0.025
                        }
                    }
                    235 | 251 if new => {
                        if upper {
                            0.25
                        } else {
                            0.04
                        }
                    }
                    240 | 245 | 247 | 252..=254 if upper => {
                        if new {
                            0.18
                        } else {
                            0.012
                        }
                    }
                    240 | 245 | 247 | 252..=254 if new => 0.018,
                    _ => 0.,
                };
                w *= 1. - diffuse;
            }
            // During a falling formant, move some power out of the
            // harmonic line into the adjacent noise bands.
            let mid = ((f - 650.) / 400.).clamp(0., 1.) * ((2650. - f) / 500.).clamp(0., 1.);
            if decay == 150 || decay >= 165 {
                let old = self.amp[i];
                let fall = ((old - a) / (old + a + 1e-8)).clamp(0., 1.);
                let spread = if decay == 150 {
                    0.05 * mid + fall * 0.22 * mid
                } else {
                    0.025 * mid + 0.075 * mid * fall
                };
                w *= 1. - spread;
            }
            // On voiced attacks, reserve the lower harmonics for the pulse.
            // Selectively retain diffuse excitation on upper partials.
            if timbre != 0 && is_voiced {
                let gate = match timbre {
                    72..=74 | 79..=81 if f < 900. => 0.,
                    72 | 79 => 1.,
                    73 | 80 => 0.4 + 0.6 * ((f - 1500.) / 600.).clamp(0., 1.),
                    74 | 81 => 0.5,
                    _ if f < 900. => 0.,
                    _ => 0.35,
                };
                w = 1. - (1. - w) * gate;
            }
            if matches!(self.profile, 354 | 358) {
                w *= if self.profile >= 358 {
                    1. - 0.008 - 0.03 * u
                } else {
                    1. - 0.016 - 0.075 * u
                };
            }
            // Re-form upper harmonics more cleanly when a low voice
            // restarts. Transfer power from noise back to the same partial,
            // leaving unvoiced consonants and established carriers alone.
            if matches!(self.profile, 653 | 654) && is_voiced && (reset || self.amp[i] == 0.) {
                let register = ((self.low_register - 0.54) / 0.26).clamp(0., 1.);
                let pitch = ((185. - hz) / 50.).clamp(0., 1.);
                let upper = ((f - 1100.) / 400.).clamp(0., 1.);
                w += (1. - w) * (register * pitch * upper) * 0.82;
            }
            voiced_share[i] = w;
            amplitude[i] = a * w.sqrt();
            if epoch.is_some() {
                if w < 1. {
                    mixed::spread(&mut model.noise, f, hz, (a * (1. - w).sqrt()) as f32);
                }
                continue;
            }
            // Hold a stable fundamental and vary phase progressively higher up.
            let phase = if hybrid {
                let bend = match control {
                    41 => 0.42,
                    42 | 48 | 50 | 52 | 54 => 0.92,
                    43 | 47 | 49 | 51 | 53 | 55 => 0.25,
                    _ => {
                        if id & 1 == 0 {
                            0.18
                        } else {
                            0.68
                        }
                    }
                };
                angles[i] * 0.68 + bend * PI * (k - 1.) * k / (n as f64)
            } else if natural {
                angles[i]
            } else {
                TAU * ((i * i) % 67) as f64 / 67.
            };
            // Keep the vocal tract response and excitation separate. A large
            // quadratic phase term would sweep one pulse across the bands.
            // Retain each carrier's phase perturbation until a pitch break.
            let phase = if pulse {
                let bend = if rx == 112 { 0. } else { -0.12 };
                let tract = if rx <= 115 { 0.68 } else { 1. };
                let source = match rx {
                    112 | 115 => 0.,
                    127 => 0.25 * PI + 0.32 * (k * 14.7).sin(),
                    141 => 0.25 * PI + 0.85 * (k * 14.7).sin(),
                    _ => {
                        if reset || self.amp[i] == 0. {
                            self.scatter[i] = self.random() / PI;
                        }
                        let amount = if rx == 129 { 0.85 } else { 1.45 };
                        0.25 * PI + amount * self.scatter[i]
                    }
                };
                source + tract * angles[i] + bend * PI * (k - 1.) * k / n as f64
            } else {
                phase
            };
            let drift = if hybrid {
                if diffuse {
                    self.random() * u * 0.25
                } else {
                    0.
                }
            } else if diffuse {
                self.random() * u * 0.48
            } else {
                0.
            };
            target[i] = if reset || self.amp[i] == 0. {
                phase + drift
            } else {
                self.offset[i] + wrap(phase - self.offset[i]).clamp(-1.4, 1.4) + drift
            };
            // Preserve each harmonic's phase trajectory across adjacent frames.
            // Limit how far it can follow a changing vocal tract estimate.
            if timing != 0 && !reset && self.amp[i] > 0. {
                let follow = match timing {
                    62 | 97..=99 => 0.,
                    61 | 66 => 0.55,
                    82 | 83 => 1.,
                    _ => 0.3,
                };
                target[i] = self.offset[i] + (target[i] - self.offset[i]) * follow;
            }
            // Continuous phase, with independent small frequency shifts
            // concentrated around the middle formants.
            if decay >= 156 && self.amp[i] > 0. && !reset {
                let strength = if matches!(timbre, 74 | 81) {
                    1.65 * mid + 0.7 * u
                } else if decay == 156 {
                    1.8 * mid
                } else {
                    1.25 * mid + 0.33 * u
                };
                target[i] += strength * (2. * rand_unit(&mut self.breath.seed) - 1.);
            }
            if hybrid && w < 1. {
                mixed::spread(&mut model.noise, f, hz, (a * (1. - w).sqrt()) as f32);
            } else if w < 1. {
                let lo = ((f - hz * 0.5) * 0.035).ceil().max(1.) as usize;
                let hi = (((f + hz * 0.5) * 0.035).ceil() as usize).min(140);
                if hi <= lo {
                    continue;
                }
                let g = a * ((1. - w) / (hi - lo) as f64).sqrt();
                for bin in lo..hi {
                    let (mut s, mut c) = self.random().sin_cos();
                    let (ds, dc) = (TAU * bin as f64 / 280.).sin_cos();
                    for z in &mut noise {
                        *z += g * s;
                        (s, c) = (s * dc + c * ds, c * dc - s * ds);
                    }
                }
            }
        }
        if let Some(kind @ (8..=15 | 40..=47 | 56..)) = epoch {
            // These variants replace all of the oscillator-based noise.
            return self.excitation(kind, hz, amplitude, angles, noise, &model.noise);
        }
        if mode >= 216 {
            let ramp = match mode {
                247..=252 => 104.,
                253 => 112.,
                254 => 120.,
                _ => 80.,
            };
            let lower = if let Some(kind @ 48..) = epoch {
                std::array::from_fn(|b| {
                    model.noise[b] * (1. - epochs::Epochs::fraction(kind, b)).sqrt()
                })
            } else {
                model.noise
            };
            self.bank.render(
                &lower,
                &mut noise,
                ramp,
                if matches!(decay, 187 | 190) {
                    decay
                } else {
                    timing
                },
            );
        } else if hybrid {
            let index = std::cell::Cell::new(0);
            let samples = std::cell::RefCell::new([0.; 160]);
            self.noise_synth.render_mapped(&model, |sample| {
                let i = index.get();
                samples.borrow_mut()[i] = f64::from(sample);
                index.set(i + 1);
                0.
            });
            noise[..160].copy_from_slice(&samples.into_inner());
        }
        if let Some(kind) = epoch {
            return self.excitation(kind, hz, amplitude, angles, noise, &model.noise);
        }
        // Draw the spectrum of the breath component only from harmonics
        // losing voicing. Its envelope begins and ends within this packet.
        let mut breath = [0.; 280];
        if matches!(decay, 135 | 140 | 180 | 187 | 190) {
            let mut hiss = [0.; 40];
            let width = if decay == 135 {
                self.hz
            } else {
                (self.hz * 1.8).max(220.)
            };
            for i in 0..56 {
                if self.amp[i] > 0. && amplitude[i] == 0. {
                    mixed::spread(
                        &mut hiss,
                        self.hz * (i + 1) as f64,
                        width,
                        self.amp[i] as f32,
                    );
                }
            }
            self.breath.last = hiss;
            self.breath
                .render(&hiss, &mut breath, 104., if decay >= 180 { 99 } else { 0 });
        }
        let mut loss = [0.; 56];
        if decay == 173 {
            for i in 0..56 {
                if self.amp[i] > 0. && amplitude[i] == 0. {
                    loss[i] = (2. * rand_unit(&mut self.breath.seed) - 1.) * 4.;
                }
            }
        }
        let mut phase = self.phase;
        let mut last = phase;
        let mut output = [0.; 160];
        for (j, sample) in output.iter_mut().enumerate() {
            let duration = match trial {
                96 if transition == 188 => 116.,
                96 if transition >= 184 => 114.,
                96 => 112.,
                104.. => 110.,
                _ => 120.,
            };
            let t = ((j as f64 + 0.5) / duration).min(1.);
            // At pitch breaks, unrelated oscillators add in power. A linear
            // amplitude ramp would dip at its midpoint, causing 50 Hz flutter.
            let (s, c) = if matches!(mode, 245 | 252) {
                (t.powf(0.8), (1. - t).powf(0.9))
            } else if transition >= 163 {
                let exponent = if transition < 184 {
                    0.70
                } else if reset {
                    0.90
                } else {
                    0.66
                };
                (t.powf(exponent), (1. - t).powf(exponent))
            } else if trial >= 96 {
                (t.sqrt(), (1. - t).sqrt())
            } else if trial == 87 {
                (PI * 0.5 * t).sin_cos()
            } else if hybrid {
                (t, 1. - t)
            } else {
                (PI * 0.5 * t).sin_cos()
            };
            let (fade, air) = match decay {
                135 => (1. - (1. - t).powf(5.6), 1.),
                140 => (t, 0.65),
                180 => (1. - (1. - t).powf(2.), 0.35),
                187 | 190 => (1. - (1. - t).powf(1.7), 0.45),
                _ => (0., 0.),
            };
            let release = if timbre != 0 {
                (1. - t).powf(if timbre > 74 { 1.18 } else { 0.98 })
            } else {
                match decay {
                    116 | 150 | 156 | 165 | 166 => (1. - t).powf(1.25),
                    117 => (1. - t).powf(2.),
                    173 => (1. - t).powf(1.45),
                    _ => c * (1. - fade).sqrt(),
                }
            };
            let mut y = if !hybrid && j < 120 {
                noise[j] * s + self.tail[j] * c
            } else {
                noise[j]
            };
            if air > 0. {
                y += c * fade.sqrt() * breath[j] * air;
            }
            let pitch_t = match rx {
                153 => (j as f64 + 0.5) / 160.,
                193 => ((j as f64 + 0.5) / 124.).min(1.),
                194 | 202 => ((j as f64 + 0.5) / 136.).min(1.),
                _ => t,
            };
            let pitch = if reset {
                hz
            } else {
                self.hz + (hz - self.hz) * pitch_t
            };
            for i in 0..56 {
                let a = self.amp[i];
                let b = amplitude[i];
                if a == 0. && b == 0. {
                    continue;
                }
                let k = (i + 1) as f64;
                if reset || a == 0. || b == 0. {
                    if a != 0. {
                        let tail = if b == 0. { release } else { c };
                        y += a * tail * (last * k + self.offset[i] + loss[i] * t * t).sin();
                    }
                    if b != 0. {
                        y += b * s * (phase * k + target[i]).sin();
                    }
                } else {
                    // Scale each partial's decay by its own relative level change.
                    let mag = if timbre != 0 {
                        let power = match timbre {
                            68 | 75 => 0.,
                            69 | 76 => 0.35,
                            70 | 77 => 0.70,
                            71 | 78 => 1.1,
                            _ => 0.9,
                        };
                        let contrast = (a - b) / (a + b + 1e-8);
                        let speed = contrast.max(0.);
                        let warped = (t + power * speed * t * (1. - t)).clamp(0., 1.);
                        a + (b - a) * warped
                    } else if decay >= 165 {
                        let power = if decay == 166 { 1.2 } else { 0.6 };
                        let falling = ((a - b) / (a + b + 1e-8)).clamp(0., 1.);
                        let tilt = 1. + falling * power;
                        b + (a - b) * (1. - t).powf(tilt)
                    } else if matches!(timing, 226 | 227) {
                        let bias = (b - a) / (a + b + 1e-8);
                        let mix = t - 0.4 * bias * t * (1. - t);
                        a + (b - a) * mix
                    } else if matches!(rx, 200 | 202) {
                        (a.sqrt() * (1. - t) + b.sqrt() * t).powi(2)
                    } else {
                        a + (b - a) * t
                    };
                    let angle = phase * k + self.offset[i] + t * (target[i] - self.offset[i]);
                    y += mag * angle.sin();
                }
            }
            phase += TAU * pitch / 8000.;
            last += TAU * self.hz / 8000.;
            *sample = y;
        }
        self.phase = phase % TAU;
        self.hz = hz;
        self.amp = amplitude;
        self.voice = voiced_share;
        self.offset = target.map(wrap);
        self.tail.copy_from_slice(&noise[160..]);
        if control >= 32 {
            self.contour.apply(&mut output, trial);
        }
        output.map(|y| (soft_peak(y as f32) * 32768.).round() as i16)
    }
}

// Estimate local level relative to a longer trend. The frame to be emitted
// already exists, so interpolation here consumes no subsequent packets.
struct Contour {
    past: [f64; 160],
    last_db: f64,
}
impl Default for Contour {
    fn default() -> Self {
        Self {
            past: [0.; 160],
            last_db: 0.,
        }
    }
}
impl Contour {
    fn apply(&mut self, signal: &mut [f64; 160], mode: u8) {
        let mut power = [0.; 321];
        for (i, &sample) in self.past.iter().chain(signal.iter()).enumerate() {
            power[i + 1] = power[i] + sample * sample;
        }
        self.past = *signal;
        let level = |center: usize, width: usize| {
            let first = center.saturating_sub(width / 2).min(320 - width);
            let avg = (power[first + width] - power[first]) / width as f64;
            10. * (avg + 2.5e-6).log10()
        };
        let amount = match if mode >= 40 { 0 } else { mode & 3 } {
            0 if mode >= 104 => 0.27,
            0 if mode >= 56 => 0.23,
            0 => 0.18,
            1 => 0.32,
            2 => 0.48,
            _ => 0.66,
        };
        let mut knots = [0.; 21];
        knots[0] = self.last_db;
        for (i, gain) in knots.iter_mut().enumerate().skip(1) {
            let center = 160 + 8 * i;
            let short = if mode < 36 { 64 } else { 88 };
            let reference = if mode < 36 { 160 } else { 208 };
            let local = level(center, short);
            let slow = level(center, reference);
            let diff = (slow - local).clamp(-3., 3.);
            let active = ((local + 54.) / 18.).clamp(0., 1.);
            *gain = diff * amount * active;
        }
        // Interpolate smoothly from the exact gain at the previous boundary.
        for i in 1..=20 {
            knots[i] = knots[i - 1] + 0.42 * (knots[i] - knots[i - 1]);
        }
        if mode >= 40 {
            // Preserve frame power to first order. Taper to zero at both
            // boundaries to avoid discontinuities between adjacent frames.
            let mut correction = 0.;
            let mut weight = 0.;
            for (j, pair) in knots.windows(2).enumerate() {
                let p = power[168 + 8 * j] - power[160 + 8 * j];
                correction += p * (pair[0] + pair[1]) * 0.5;
                weight += p * (PI * (j as f64 + 0.5) / 20.).sin().powi(2);
            }
            let fraction = if mode < 48 {
                1.
            } else if mode >= 56 || mode & 2 == 0 {
                0.22
            } else {
                0.55
            };
            let adjust = fraction * (correction / weight.max(1e-6)).clamp(-0.55, 0.55);
            for (j, gain) in knots.iter_mut().enumerate() {
                *gain -= adjust * (PI * j as f64 / 20.).sin().powi(2);
            }
        }
        self.last_db = knots[20];
        for (i, y) in signal.iter_mut().enumerate() {
            let t = (i % 8) as f64 / 8.;
            let db = knots[i / 8] * (1. - t) + knots[i / 8 + 1] * t;
            *y *= 10f64.powf(db * 0.05);
        }
    }
}

// A single oscillator per 100 Hz band. Keep its phase continuous but
// refresh frequency every 40 samples so noise cannot hold a frame-long tone.
// Amplitude interpolation is independent of these 5 ms frequency updates.
struct Bank {
    phase: [f64; 40],
    seed: u32,
    last: [f32; 40],
}
fn rand_unit(seed: &mut u32) -> f64 {
    *seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
    (*seed >> 8) as f64 / 16777216.
}
impl Default for Bank {
    fn default() -> Self {
        let mut seed = 16283;
        let phase = std::array::from_fn(|_| {
            // Keep the initial phase sequence of the four-carrier comparison.
            let angle = TAU * rand_unit(&mut seed);
            for _ in 1..4 {
                rand_unit(&mut seed);
            }
            angle
        });
        Self {
            phase,
            seed,
            last: [0.; 40],
        }
    }
}
impl Bank {
    fn independent() -> Self {
        let mut seed = 48483;
        let phase = std::array::from_fn(|_| TAU * rand_unit(&mut seed));
        Self {
            phase,
            seed,
            last: [0.; 40],
        }
    }

    fn render(&mut self, bins: &[f32; 40], noise: &mut [f64; 280], ramp: f32, timing: u8) {
        for (b, phase) in self.phase.iter_mut().enumerate() {
            let old = self.last[b];
            let change = bins[b] - old;
            // Release high-energy noise quickly at consonant boundaries.
            let ramp = match timing {
                93 if change < 0. => 82.,
                94 if change > 0. => 125.,
                97..=99 | 102 | 103 | 217 | 187 | 190 => {
                    if change > 0. {
                        125.
                    } else {
                        82.
                    }
                }
                226 | 227 => {
                    if change > 0. {
                        120.
                    } else {
                        88.
                    }
                }
                _ => ramp,
            };
            for start in (0..160).step_by(40) {
                // Spread anchors by a golden-ratio rotation, then move around
                // the anchor independently on each frequency update.
                let random = rand_unit(&mut self.seed);
                let slot = if timing == 0 {
                    random
                } else {
                    let anchor = 0.5 + (b as f64 * 0.618034).fract() - 0.5;
                    let weight = match timing {
                        190 if b > 10 => 0.65,
                        190 => 0.55,
                        98 | 102 => 0.48,
                        65 | 66 | 83 | 99 | 103 | 227 => 0.55,
                        _ => 0.4,
                    };
                    anchor * weight + random * (1. - weight)
                };
                let step = TAU * (b as f64 + slot) / 80.;
                let (mut s, mut co) = phase.sin_cos();
                let (ds, dc) = step.sin_cos();
                for j in start..start + 40 {
                    let mix = ((j + 1) as f32 / ramp).min(1.);
                    noise[j] += f64::from(old + mix * change) * s;
                    (s, co) = (s * dc + co * ds, co * dc - s * ds);
                }
                *phase = (*phase + step * 40.) % TAU;
            }
        }
        self.last = *bins;
    }
}
