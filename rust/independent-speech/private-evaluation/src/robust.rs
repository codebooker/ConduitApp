//! Opt-in transmitter conventions. Uses only independently derived parameter paths.
use super::*;

#[derive(Default, Clone)]
pub(super) struct Tracker {
    pub mask: u8,
    pub band_mode: u8,
    pub harmonic: u8,
    previous_power: [f64; 8],
    confidence: [f64; 8],
    pub alternate: History,
    last_voice: Option<(u8, f64)>,
    prior_gain_error: f64,
}

pub(super) fn pitch(f: f64, original: u8) -> u8 {
    // Minimize deviations from the measured fundamental under two
    // reconstruction conventions, with a cost for changing block boundaries.
    let mut choice = original;
    let mut cost = f64::INFINITY;
    for i in original.saturating_sub(1)..=(original + 1).min(119) {
        let (a, na) = shape(i);
        let (b, nb) = mixed::grid(i, 64);
        let cents = |hz: f64| 1200. * (hz / f).log2();
        let score = 0.65 * cents(a).powi(2)
            + 0.35 * cents(b).powi(2)
            + if na == nb { 0. } else { 18. * 18. };
        if score < cost {
            choice = i;
            cost = score;
        }
    }
    choice
}
fn resample(x: &[f64], n: usize) -> Vector {
    let mut out: Vector = (1..=n)
        .map(|j| {
            let k = (j as f64 * x.len() as f64 / n as f64 - 1.).max(0.);
            x[k.floor() as usize] * (1. - k.fract()) + x[k.ceil() as usize] * k.fract()
        })
        .collect();
    center(&mut out);
    out
}
fn spectral_cost(v: Indices, target: &[f64], weights: &[f64]) -> f64 {
    let decoded = expand(v, target.len());
    decoded
        .iter()
        .zip(target)
        .zip(weights)
        .map(|((&d, &t), &w)| w * (d - t).powi(2))
        .sum::<f64>()
        / target.len() as f64
}
fn combine(mut a: Indices, b: Indices, part: usize) -> Indices {
    match part {
        0 => a.prba13 = b.prba13,
        1 => a.prba47 = b.prba47,
        _ => a.hoc[part - 2] = b.hoc[part - 2],
    }
    a
}
impl Tracker {
    pub fn spectrum(&self, v: &mut Indices, x: &[f64], mags: &[f64]) {
        let (hz, n) = mixed::grid(v.pitch, 64);
        let logs: Vector = mags.iter().map(|x| x.log2()).collect();
        let mut alt = resample(&logs, n);
        let alt_mags: Vector = alt.iter().map(|x| x.exp2()).collect();
        for (x, pred) in alt
            .iter_mut()
            .zip(self.alternate.prediction_mode(hz, n, 66))
        {
            *x -= pred;
        }
        let mut blend = resample(&alt, x.len());
        for (j, b) in blend.iter_mut().enumerate() {
            *b = 0.63 * x[j] + 0.37 * (*b);
        }
        let proposal = |r: &[f64], m: &[f64]| {
            let (prba13, prba47, hoc) = quantize(r);
            let mut p = Indices {
                prba13,
                prba47,
                hoc,
                ..*v
            };
            experimental::refine(&mut p, r, m);
            p
        };
        let candidates = [*v, proposal(&blend, mags), proposal(&alt, &alt_mags)];
        let weights = |m: &[f64]| {
            let peak = m.iter().copied().fold(0., f64::max);
            m.iter()
                .map(|x| 0.20 + (x / peak).sqrt())
                .collect::<Vector>()
        };
        let w = weights(mags);
        let z = weights(&alt_mags);
        let score = |p| 0.63 * spectral_cost(p, x, &w) + 0.37 * spectral_cost(p, &alt, &z);
        let mut cost = score(*v);
        for p in candidates {
            let next = score(p);
            if next < cost {
                cost = next;
                *v = p;
            }
        }
        for part in 0..6 {
            for p in candidates {
                let q = combine(*v, p, part);
                if q == *v {
                    continue;
                }
                let next = score(q);
                if next < cost {
                    cost = next;
                    *v = q;
                }
            }
        }
    }
    pub fn voice(&mut self, bands: &[(f64, f64); 8], hz: f64, mags: &[f64], global: f64) -> u8 {
        let mut power = [0.; 8];
        let mut measured = [0.; 8];
        for (k, m) in mags.iter().enumerate() {
            let f = (k + 1) as f64 * hz;
            if (1..=5).contains(&self.band_mode) {
                let j = super::bands::index(self.band_mode, f, hz);
                let source = super::bands::index(0, f, hz);
                power[j] += m * m;
                measured[j] += m * m * bands[source].1;
                continue;
            }
            let l = f - hz * 0.5;
            let r = f + hz * 0.5;
            for (j, e) in power.iter_mut().enumerate() {
                let overlap = (r.min(500. * (j + 1) as f64) - l.max(500. * j as f64)).max(0.);
                *e += overlap / hz * m * m;
            }
        }
        let sum = power.iter().sum::<f64>().max(1e-12);
        let stable = self
            .last_voice
            .map_or(0., |(_, last)| (1. - (hz / last).log2().abs() * 4.).max(0.));
        let mut confidence = bands.map(|v| v.1);
        if (1..=5).contains(&self.band_mode) {
            for j in 0..8 {
                if power[j] > 0. {
                    confidence[j] = measured[j] / power[j];
                }
            }
        }
        if self.harmonic & 2 != 0 {
            for i in 0..8 {
                let change = ((power[i] + 1.) / (self.previous_power[i] + 1.))
                    .log2()
                    .abs();
                let persistence = (1. - change / 3.).clamp(0., 1.) * stable;
                let prior = self.confidence[i];
                let raw = confidence[i];
                let coefficient = if raw >= prior {
                    0.14
                } else if i < 3 {
                    0.40
                } else {
                    0.20
                };
                confidence[i] = if global > 0. {
                    raw + coefficient * persistence * (prior - raw)
                } else {
                    0.
                };
            }
        }
        self.confidence = confidence;
        let idx = best(32, |k| {
            if !super::bands::allowed(self.band_mode, k) {
                return f64::INFINITY;
            }
            bands
                .iter()
                .enumerate()
                .map(|(j, _)| {
                    let p = confidence[j];
                    let f = j as f64 * 500. + 250.;
                    let state = voiced(k, f);
                    let previous = self.last_voice.is_some_and(|(v, _)| voiced(v as usize, f));
                    let mut tie = if state != previous {
                        0.12 * stable * (1. - (2. * p - 1.).abs())
                    } else {
                        0.
                    };
                    if self.harmonic & 2 != 0 {
                        let ratio = ((power[j] + 1.) / (self.previous_power[j] + 1.))
                            .log2()
                            .abs();
                        tie *= if ratio > 2. {
                            0.1
                        } else if previous && j < 3 {
                            1.6
                        } else {
                            0.7
                        };
                    }
                    let w = (power[j] / sum + 0.002).powf(if self.harmonic & 8 != 0 {
                        0.85
                    } else {
                        0.55
                    });
                    let target = if global == 0. {
                        0.
                    } else {
                        0.90 * p + 0.1 * global
                    };
                    let target = if self.harmonic & 4 != 0 {
                        let upper = ((f - 1200.) / 2200.).clamp(0., 1.);
                        (target - 0.18 * upper * (1. - 0.45 * global)).max(0.)
                    } else {
                        target
                    };
                    w * ((f64::from(state) - target).powi(2) + tie)
                })
                .sum()
        }) as u8;
        self.previous_power = power;
        self.last_voice = Some((idx, hz));
        idx
    }
    pub fn commit_gain(&mut self, old: u8, new: u8) {
        if old != new {
            self.prior_gain_error = (self.prior_gain_error + PROFILE[1][old as usize]
                - PROFILE[1][new as usize])
                .clamp(-0.35, 0.35);
        }
    }
    pub fn preview_gain(&self, delta: f64, adjustment: f64) -> u8 {
        let mut copy = Self {
            prior_gain_error: self.prior_gain_error,
            ..Self::default()
        };
        copy.gain(delta, adjustment)
    }
    pub fn gain(&mut self, delta: f64, adjustment: f64) -> u8 {
        // Keep the geometric gain target, limit the influence of large
        // harmonic peaks, and lightly feed back prior quantization error.
        let target = delta + 0.22 * adjustment.clamp(-0.8, 0.8);
        let desired = target + 0.30 * self.prior_gain_error;
        let i = best(32, |i| (PROFILE[1][i] - desired).abs());
        self.prior_gain_error = (target - PROFILE[1][i]).clamp(-0.35, 0.35);
        i as u8
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn grids() {
        let mut changed = 0;
        let mut mismatched = 0;
        for i in 0..120 {
            let hz = pitch_center(i).unwrap();
            let j = pitch(hz, i);
            assert!(j.abs_diff(i) <= 1 && j < 120);
            changed += usize::from(i != j);
            mismatched += usize::from(shape(i).1 != mixed::grid(i, 64).1);
        }
        eprintln!("at center, {changed} pitch codes changed, {mismatched} candidate disagreements");
        assert!(mismatched > 0);
        for a in 10..=56 {
            let mut x: Vector = (0..a).map(|j| j as f64).collect();
            center(&mut x);
            for b in 10..=56 {
                let y = resample(&x, b);
                assert_eq!(y.len(), b);
                assert!(mean(&y).abs() < 1e-10);
            }
        }
    }
    #[test]
    fn hysteresis() {
        let mut t = Tracker::default();
        let mags = [1.; 30];
        let mut bands = [(1., 1.); 8];
        let mut v = t.voice(&bands, 125., &mags, 1.);
        assert!(voiced(v as usize, 125.));
        bands.fill((1., 0.49));
        v = t.voice(&bands, 125., &mags, 0.5);
        assert!(voiced(v as usize, 125.));
        v = t.voice(&bands, 125., &mags, 0.);
        assert!(!voiced(v as usize, 125.));
        for i in -200..200 {
            assert!(t.gain(i as f64 * 0.1, 0.5) < 32);
            assert!(t.prior_gain_error.abs() <= 0.35);
        }
    }
}
