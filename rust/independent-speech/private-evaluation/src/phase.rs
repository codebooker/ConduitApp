//! Temporal phase agreement of demodulated harmonics, pooled within each band.
use super::*;
use next::Context;
type Bands = [(f64, f64); 8];

pub(super) fn confidence(x: &[f64; 480], f: f64) -> [[f64; 2]; 8] {
    let df = vowel::slope(x, f);
    let mut z = [[(0., 0.); 3]; 64];
    let count = ((3950. / f) as usize).min(z.len());
    for (i, &sample) in x.iter().enumerate() {
        let t = i as f64 - 240.;
        let u = t * (f + 0.5 * df * t) / 8000.;
        if u.abs() >= 1.8 {
            continue;
        }
        let weights = [-0.8, 0., 0.8].map(|offset| {
            let d = (u - offset).abs().min(1.);
            (1. + (PI * d).cos()) * (1. + df * t / f)
        });
        let (s, c) = (2. * PI * u).sin_cos();
        let (mut a, mut b) = (sample, 0.);
        for h in &mut z[..count] {
            (a, b) = (a * c - b * s, a * s + b * c);
            for (value, w) in h.iter_mut().zip(weights) {
                value.0 += a * w;
                value.1 += b * w;
            }
        }
    }
    // Normalize before pooling to avoid domination by a single strong harmonic.
    let mut sums = [[(0., 0.); 2]; 8];
    for (i, h) in z[..count].iter().enumerate() {
        let band = ((i + 1) as f64 * f / 500.) as usize;
        for (pair, out) in h.windows(2).zip(&mut sums[band]) {
            let (a, b) = pair[0];
            let (c, d) = pair[1];
            let left = a.hypot(b);
            let right = c.hypot(d);
            let w = left.min(right).sqrt();
            out.0 += w * (a * c + b * d) / (left * right).max(1e-12);
            out.1 += w;
        }
    }
    sums.map(|pairs| pairs.map(|(v, w)| ((v / w.max(1e-12) - 0.36) / 0.57).clamp(0., 1.)))
}

pub(super) fn adjust(id: u8, ctx: &Context, mut bands: Bands) -> Bands {
    let Some(f) = ctx.pitch else {
        return bands;
    };
    for ((_, p), [a, b]) in bands.iter_mut().zip(confidence(&ctx.x, f)) {
        let (target, w) = match id {
            1 => ((a + b) * 0.5, 0.35),
            2 => (a * 0.2 + b * 0.8, 0.35),
            3 => ((a + b) * 0.5, 0.35 * (1. - (2. * *p - 1.).abs()).max(0.)),
            4 => (if b > a { b } else { a * 0.6 + b * 0.4 }, 0.25),
            _ => continue,
        };
        *p += w * (target - *p);
    }
    bands
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn phase_invariant() {
        for offset in [0., 0.6, 2.8] {
            let x = std::array::from_fn(|i| {
                (1..=31)
                    .map(|k| (2. * PI * i as f64 * k as f64 / 64. + offset * (k * k) as f64).sin())
                    .sum()
            });
            assert!(confidence(&x, 125.).iter().flatten().all(|&v| v > 0.99));
        }
        assert_eq!(confidence(&[0.; 480], 125.), [[0.; 2]; 8]);
    }
}

// In the demodulated frame, a frequency offset rotates harmonic k by
// 2*pi*k*df*separation/8000. Estimate the fractional frequency residual
// jointly from adjacent pitch-synchronous windows with a robust location fit.
pub(super) fn refine(x: &[f64; 480], f: f64, strength: f64, id: u8) -> f64 {
    if strength < 0.15 {
        return f;
    }
    let df = vowel::slope(x, f);
    let mut z = [[(0., 0.); 2]; 48];
    let count = ((3400. / f) as usize).min(z.len());
    for (i, &sample) in x.iter().enumerate() {
        let t = i as f64 - 240.;
        let u = t * (f + 0.5 * df * t) / 8000.;
        if u.abs() >= 1.5 {
            continue;
        }
        let weights = [-0.5, 0.5].map(|offset| {
            let d = (u - offset).abs().min(1.);
            (1. + (PI * d).cos()) * (1. + df * t / f)
        });
        let (s, c) = (-2. * PI * u).sin_cos();
        let (mut a, mut b) = (sample, 0.);
        for h in &mut z[..count] {
            (a, b) = (a * c - b * s, a * s + b * c);
            for (value, w) in h.iter_mut().zip(weights) {
                value.0 += a * w;
                value.1 += b * w;
            }
        }
    }
    let mut terms = [(0., 0.); 48];
    for (i, &[(a, b), (c, d)]) in z[..count].iter().enumerate() {
        let k = (i + 1) as f64;
        let delta = (a * d - b * c).atan2(a * c + b * d) / (2. * PI * k);
        let support = a.hypot(b).min(c.hypot(d));
        let taper = if id == 3 {
            1. / (1. + (k * f / 850.).powi(2))
        } else {
            k.min(8.)
        };
        terms[i] = (delta, support.powi(2) * taper);
    }
    let mut shift = 0.;
    for _ in 0..3 {
        let (mut sum, mut norm) = (0., 1e-10);
        for &(delta, p) in &terms[..count] {
            let w = p / (1. + ((delta - shift) / 0.012).powi(2));
            sum += w * delta;
            norm += w;
        }
        shift = sum / norm;
    }
    let offset = match id {
        4 => 32.,
        5 => -32.,
        _ => 0.,
    };
    let blend = match id {
        1 | 8 => 0.45,
        9 => 0.25,
        10 => 0.35,
        11 => 0.15,
        6 | 7 => 0.45 * agreement(&terms[..count], shift, strength, id == 7),
        _ => 1.,
    };
    let correction =
        blend * ((strength - 0.15) / 0.45).min(1.) * (shift + offset * df / f).clamp(-0.035, 0.035);
    let adjusted = (f * (1. + correction)).clamp(64., 405.);
    if id == 8 && pitch_index(f as f32 as f64) != pitch_index(adjusted as f32 as f64) {
        f
    } else {
        adjusted
    }
}

// Test whether the phase residual is supported by more than one harmonic.
// Cap the influence of a single formant by using amplitude instead of power.
// The stricter test removes the strongest line altogether.
fn agreement(terms: &[(f64, f64)], shift: f64, strength: f64, strict: bool) -> f64 {
    let top = terms
        .iter()
        .enumerate()
        .max_by(|a, b| a.1.1.total_cmp(&b.1.1))
        .map(|(i, _)| i);
    let mut yes = 0.;
    let mut total = 1e-10;
    for (i, &(d, p)) in terms.iter().enumerate() {
        if strict && Some(i) == top {
            continue;
        }
        let w = p.sqrt();
        let width = if strict { 0.008 } else { 0.013 };
        yes += w / (1. + ((d - shift) / width).powi(2));
        total += w;
    }
    let (floor, min_strength) = if strict { (0.52, 0.5) } else { (0.32, 0.25) };
    ((yes / total - floor) / 0.28).clamp(0., 1.) * ((strength - min_strength) / 0.3).clamp(0., 1.)
}

#[cfg(test)]
mod drift_checks {
    use super::*;
    #[test]
    fn harmonic_agreement() {
        let lines = [(0.01, 100.), (-0.03, 1.), (0.05, 1.)];
        assert_eq!(agreement(&lines, 0.01, 1., true), 0.);
        assert_eq!(agreement(&[(0.01, 1.); 4], 0.01, 1., true), 1.);
        assert_eq!(agreement(&[(0.01, 1.); 4], 0.01, 0.2, false), 0.);
    }
    #[test]
    fn recover_offset() {
        for actual in [90., 160., 280.] {
            let x = std::array::from_fn(|i| {
                (1..=7)
                    .map(|k| {
                        (2. * PI * i as f64 * k as f64 * actual / 8000. + 0.3 * (k * k) as f64)
                            .sin()
                    })
                    .sum()
            });
            for ratio in [0.989, 1.011] {
                let start = actual * ratio;
                let fit = refine(&x, start, 1., 2);
                assert!((fit / actual - 1.).abs() < 0.002, "{actual}, {fit}");
                assert_eq!(refine(&x, start, 0., 2), start);
            }
        }
    }
}
