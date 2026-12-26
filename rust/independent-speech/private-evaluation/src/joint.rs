//! Harmonic regression with a residual noise spectrum, independent of scoring.
use super::*;
use next::{Context, energy};

use std::collections::VecDeque;
use std::sync::Arc;
type Bands = [(f64, f64); 8];

// The scout runs at most two frames ahead. Keep exactly the measurements
// needed by the current frame and its two speculative future encodes.
// Never store mutable prediction history or a quantized decision here.
#[derive(Default, Clone)]
pub(super) struct Cache(VecDeque<Arc<Measured>>);

pub(super) struct Measured {
    ctx: Context,
    input: Samples,
    hz: f64,
    mode: u8,
    pub magnitudes: Vector,
    pub bands: Bands,
    pub fit: Fit,
    pub input_energy: ([f64; 13], [f64; 4]),
}

impl Cache {
    pub fn find(
        &self,
        ctx: &Context,
        input: &Samples,
        hz: f64,
        n: usize,
        mode: u8,
    ) -> Option<Arc<Measured>> {
        self.0
            .iter()
            .find(|m| {
                m.mode == mode
                    && m.hz.to_bits() == hz.to_bits()
                    && m.magnitudes.len() == n
                    && m.ctx.flags == ctx.flags
                    && m.ctx.pitch.map(f64::to_bits) == ctx.pitch.map(f64::to_bits)
                    && m.ctx.strength.to_bits() == ctx.strength.to_bits()
                    && &m.input == input
                    && m.ctx
                        .x
                        .iter()
                        .zip(&ctx.x)
                        .all(|(x, y)| x.to_bits() == y.to_bits())
            })
            .cloned()
    }
    pub fn insert(&mut self, item: Measured) -> Arc<Measured> {
        if self.0.len() == 3 {
            self.0.pop_front();
        }
        let item = Arc::new(item);
        self.0.push_back(item.clone());
        item
    }
}
impl Measured {
    pub fn new(
        ctx: &Context,
        input: &Samples,
        hz: f64,
        mode: u8,
        magnitudes: &[f64],
        bands: Bands,
        fit: Fit,
    ) -> Self {
        Self {
            input_energy: modulation::measure(&ctx.x[120..280], true),
            ctx: ctx.clone(),
            input: *input,
            hz,
            mode,
            magnitudes: magnitudes.to_vec(),
            bands,
            fit,
        }
    }
}

#[derive(Clone)]
pub(super) struct Fit {
    pub voicing: [f64; 8],
    amplitude: Vector,
    reliability: f64,
}

impl Fit {
    pub fn period(&self, id: u8, bands: [(f64, f64); 8], ctx: &Context) -> [(f64, f64); 8] {
        let Some(f) = ctx.pitch else {
            return bands;
        };
        let evidence = (id == 10).then(|| phase::confidence(&ctx.x, f));
        std::array::from_fn(|j| {
            let (energy, p) = bands[j];
            let model = self.voicing[j];
            let confidence = (2. * model - 1.).abs();
            let uncertain = (1. - (2. * p - 1.).abs()).clamp(0., 1.);
            let w = if let Some(pairs) = &evidence {
                let [a, b] = pairs[j];
                // Limit changes when the periodicity test disagrees with
                // the inferred periodic fraction or across the center.
                let agreement = (1. - (model - 0.5 * (a + b)).abs() / 0.65).clamp(0., 1.);
                0.42 * agreement * (1. - (a - b).abs())
            } else if id == 9 {
                0.42 * (0.25 + 0.75 * self.reliability)
                    * (0.4 + 0.6 * uncertain)
                    * (0.55 + 0.45 * confidence)
            } else {
                0.21
            };
            (energy, p + w * (model - p))
        })
    }
    pub fn blend_voice(&self, i: usize, original: f64) -> f64 {
        let difference = self.voicing[i] - original;
        let w = 0.42 * self.reliability / (1. + (difference / 0.55).powi(2));
        original + w * difference
    }
    pub fn apply(&self, raw: &mut [f64], id: u8) {
        let mix = match id {
            1 => 0.4,
            2 => 1.,
            _ => 0.55,
        };
        let norm = |x: &[f64]| x.iter().map(|a| a * a).sum::<f64>().max(1e-12);
        let original = norm(raw);
        let scale = (original / norm(&self.amplitude)).sqrt();
        for (v, &m) in raw.iter_mut().zip(&self.amplitude) {
            let proposed = (scale * m).max(0.125);
            // Keep the joint fit on close lines but attenuate the
            // influence of large isolated spectral disagreements.
            let mix = if id == 7 {
                let d = (proposed / *v).log2().abs();
                mix * (0.45 + 0.55 * self.reliability) / (1. + (d / 1.25).powi(4))
            } else {
                mix
            };
            *v = ((*v).powi(2) * (1. - mix) + proposed.powi(2) * mix)
                .sqrt()
                .max(0.125);
        }
        if id == 7 {
            let scale = (original / norm(raw)).sqrt();
            for v in raw {
                *v = (*v * scale).max(0.125);
            }
        }
    }
}

pub(super) fn fit(ctx: &Context, hz: f64, n: usize, adaptive: bool) -> Fit {
    let f = ctx.pitch.unwrap_or(hz).clamp(64., 405.);
    let df = if ctx.pitch.is_some() {
        vowel::slope(&ctx.x, f)
    } else {
        0.
    };
    let half = (12800. / f).round().clamp(92., 160.) as usize;
    let len = 2 * half;
    let mut residual = vec![0.; len];
    let mut w2 = 0.;
    let harmonics = if ctx.pitch.is_some() {
        n.min((3930. / f) as usize)
    } else {
        0
    };
    // Each stored row is one tapered basis vector. Work directly with
    // the residual so every line is fitted conditional on every other line.
    let dims = if adaptive { 4 } else { 2 };
    let mut basis = vec![0.; len * dims * harmonics];
    for (i, r) in residual.iter_mut().enumerate() {
        let t = i as f64 - half as f64 + 0.5;
        let u = t / half as f64;
        let w = 0.5 + 0.5 * (PI * u).cos();
        w2 += w * w;
        *r = w * ctx.x[240 - half + i];
        let (s, c) = (2. * PI * t * (f + 0.5 * df * t) / 8000.).sin_cos();
        let (mut a, mut b) = (w, 0.);
        for row in basis.chunks_exact_mut(len * dims) {
            (a, b) = (a * c - b * s, a * s + b * c);
            row[i] = a;
            row[len + i] = b;
            if adaptive {
                row[2 * len + i] = a * u;
                row[3 * len + i] = b * u;
            }
        }
    }
    let mut coeff = vec![0.; dims * harmonics];
    let norms: Vector = basis
        .chunks_exact(len)
        .map(|row| row.iter().map(|x| x * x).sum())
        .collect();
    let ridge = w2 * (0.009 + 0.035 * (1. - ctx.strength));
    // Three alternating coordinate sweeps approximate regularized least
    // squares. A stronger relative penalty keeps the linear terms small.
    for pass in 0..3 {
        for j in 0..coeff.len() {
            let k = if pass == 1 { coeff.len() - 1 - j } else { j };
            let row = &basis[k * len..(k + 1) * len];
            let d = row.iter().zip(&residual).map(|(a, b)| a * b).sum::<f64>();
            let lambda = if k % dims >= 2 { 0.10 * w2 } else { ridge };
            let step = (d - lambda * coeff[k]) / (norms[k] + lambda);
            coeff[k] += step;
            for (v, &b) in residual.iter_mut().zip(row) {
                *v -= step * b;
            }
        }
    }
    let mut tone = vec![0.; n];
    for (p, line) in tone.iter_mut().zip(coeff.chunks_exact(dims)) {
        *p = line[0] * line[0] + line[1] * line[1];
    }
    // Integrate the unexplained signal on a zero-padded 25 Hz grid.
    // Fold the low and high edges into the nearest representable line.
    let mut noise = vec![0.; n];
    for k in 1..160 {
        let freq = k as f64 * 25.;
        let p = 4. * energy(&residual, freq) / (320. * w2);
        let at = (freq / hz - 1.).clamp(0., (n - 1) as f64);
        noise[at.floor() as usize] += p * (1. - at.fract());
        noise[at.ceil() as usize] += p * at.fract();
    }
    let mut periodic = [0.; 8];
    let mut total = [0.; 8];
    let mut amplitude = vec![0.; n];
    for k in 0..n {
        let p = tone[k] + noise[k];
        amplitude[k] = p.sqrt().max(0.125);
        let j = (((k + 1) as f64 * hz / 500.) as usize).min(7);
        periodic[j] += tone[k];
        total[j] += p;
    }
    // Random excitation also projects onto harmonic lines. Remove a
    // window-dependent chance floor before estimating voiced probability.
    let floor = (2. * 8000. / (hz * len as f64)).clamp(0.10, 0.60);
    let voicing = std::array::from_fn(|j| {
        let ratio = periodic[j] / (total[j] + 256.);
        ((ratio - floor) / (0.92 - floor)).clamp(0., 1.)
    });
    // Compare the fitted time-varying part's integrated power with
    // the center estimate. A large slope or unexplained fraction makes
    // the center less representative of this frame.
    let slope_energy = if adaptive {
        coeff
            .as_chunks::<4>()
            .0
            .iter()
            .map(|r| r[2] * r[2] + r[3] * r[3])
            .sum::<f64>()
    } else {
        0.
    };
    let tonal = periodic.iter().sum::<f64>();
    let varying = 0.08 * slope_energy;
    let stable = tonal / (total.iter().sum::<f64>() + varying + 256.);
    let reliability = (ctx.strength * stable).sqrt().clamp(0., 1.);
    Fit {
        voicing,
        amplitude,
        reliability,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn joint_recovery() {
        let mut ctx = Context {
            flags: 79,
            contour: 12,
            refine: 0,
            strength: 1.,
            pitch: Some(125.),
            x: [0.; 480],
        };
        let exact = [3200., 1150., 1850., 1400., 520., 260., 900., 870.];
        ctx.x = std::array::from_fn(|i| {
            exact
                .iter()
                .enumerate()
                .map(|(k, &a)| {
                    a * (2. * PI * (k + 1) as f64 * i as f64 / 64. + k as f64 * 0.37).cos()
                })
                .sum()
        });
        for adaptive in [false, true] {
            let model = fit(&ctx, 125., 29, adaptive);
            let mae = exact
                .iter()
                .zip(&model.amplitude)
                .map(|(a, b)| (b / a - 1.).abs())
                .sum::<f64>()
                / 8.;
            eprintln!("joint adaptive {adaptive} relative amplitude error {mae:.5}");
            assert!(mae < 0.04);
            assert!(model.voicing[0] > 0.95 && model.voicing[1] > 0.95);
        }
        ctx.pitch = None;
        ctx.strength = 0.;
        let mut seed = 421u32;
        ctx.x = std::array::from_fn(|_| {
            seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
            (seed as i32 >> 18) as f64
        });
        let noise = fit(&ctx, 125., 29, false);
        assert_eq!(noise.voicing, [0.; 8]);
        let mut input = [1024.; 29];
        noise.apply(&mut input, 2);
        assert!((input.iter().map(|v| v * v).sum::<f64>() / 29. - 1024f64.powi(2)).abs() < 1e-6);
        ctx.x = [0.; 480];
        assert_eq!(fit(&ctx, 125., 29, true).amplitude, vec![0.125; 29]);
    }
}

#[cfg(test)]
mod adapt_tests {
    use super::*;
    use horizon::Horizon;

    #[test]
    fn adapt_voice_isolation() {
        let frames: Vec<Samples> = (0..64)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let p = 2. * PI * (139. * t + 1.7 * (7. * t).sin());
                    (3500. * (p.cos() + 0.55 * (2. * p).sin()) + 1450. * (6000. * t * t).sin())
                        as i16
                })
            })
            .collect();
        let run = |mut h: Horizon| {
            let mut y: Vec<_> = frames.iter().filter_map(|s| h.push(*s)).collect();
            y.extend(h.finish());
            y
        };
        let base = run(Horizon::branch(3).unwrap());
        let combined = run(Horizon::joint(4).unwrap());
        assert_eq!(combined, run(Horizon::adapt(0).unwrap()));
        let amplitudes = run(Horizon::adapt(1).unwrap());
        let voicing = run(Horizon::adapt(2).unwrap());
        for i in 0..frames.len() {
            assert_eq!(base[i].voicing, amplitudes[i].voicing);
            assert_eq!(combined[i].voicing, voicing[i].voicing);
        }
    }

    #[test]
    fn adapt_outlier() {
        let model = Fit {
            voicing: [1.; 8],
            amplitude: vec![10., 1000., 1200., 700.],
            reliability: 0.3,
        };
        let mut out = [1000.; 4];
        model.apply(&mut out, 7);
        assert!(out[0] > 950.);
        assert!((out.iter().map(|a| a * a).sum::<f64>() - 4e6).abs() < 0.01);
        assert!(model.blend_voice(0, 0.) < 0.1);
    }
}

#[cfg(test)]
mod period_tests {
    use super::*;
    #[test]
    fn period_limits() {
        let mut ctx = Context {
            flags: 79,
            refine: 0,
            contour: 12,
            strength: 1.,
            pitch: Some(125.),
            x: std::array::from_fn(|j| 3100. * (PI * j as f64 / 32.).sin()),
        };
        let fit = fit(&ctx, 125., 29, true);
        let bands = std::array::from_fn(|i| (1. + i as f64, i as f64 / 7.));
        let mut baseline = [1024.; 29];
        fit.apply(&mut baseline, 5);
        for id in 8..=10 {
            let mut mags = [1024.; 29];
            fit.apply(&mut mags, id);
            assert_eq!(baseline, mags);
            let output = fit.period(id, bands, &ctx);
            for (j, (e, p)) in output.into_iter().enumerate() {
                let original = bands[j].1;
                let full = 0.58 * original + 0.42 * fit.voicing[j];
                assert_eq!(e, bands[j].0);
                assert!(p >= original.min(full) - 1e-12 && p <= original.max(full) + 1e-12);
                if id == 8 {
                    assert!((p - 0.5 * (original + full)).abs() < 1e-12);
                }
            }
        }
        ctx.pitch = None;
        for id in 8..=10 {
            assert_eq!(fit.period(id, bands, &ctx), bands);
        }
    }
}

#[cfg(test)]
mod cache_tests {
    use super::*;
    #[test]
    fn cache_exact_keys_and_eviction() {
        let mut cache = Cache::default();
        let mut ctx = Context {
            flags: 79,
            contour: 12,
            refine: 0,
            pitch: Some(125.),
            strength: 0.8,
            x: [0.; 480],
        };
        let input = [0; 160];
        let mag = [1.; 29];
        let bands = [(0., 0.); 8];
        let first = cache.insert(Measured::new(
            &ctx,
            &input,
            125.,
            8,
            &mag,
            bands,
            fit(&ctx, 125., 29, true),
        ));
        assert!(Arc::ptr_eq(
            &first,
            &cache.find(&ctx, &input, 125., 29, 8).unwrap()
        ));
        assert!(cache.find(&ctx, &input, 125., 29, 9).is_none());
        assert!(cache.find(&ctx, &input, 125., 30, 8).is_none());
        assert!(cache.find(&ctx, &input, 124., 29, 8).is_none());
        assert!(cache.find(&ctx, &[1; 160], 125., 29, 8).is_none());
        let original = ctx.clone();
        ctx.x[479] = -0.;
        assert!(cache.find(&ctx, &input, 125., 29, 8).is_none());
        ctx = original.clone();
        ctx.strength = 0.8f64.next_up();
        assert!(cache.find(&ctx, &input, 125., 29, 8).is_none());
        ctx = original.clone();
        ctx.pitch = None;
        assert!(cache.find(&ctx, &input, 125., 29, 8).is_none());
        for j in 1..=3 {
            ctx.x[0] = j as f64;
            cache.insert(Measured::new(
                &ctx,
                &input,
                125.,
                8,
                &mag,
                bands,
                fit(&ctx, 125., 29, true),
            ));
        }
        assert_eq!(cache.0.len(), 3);
        assert!(cache.find(&original, &input, 125., 29, 8).is_none());
    }
}
