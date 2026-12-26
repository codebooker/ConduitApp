//! Independent closed-loop envelope search. No extra lookahead.
use super::*;

// Jacobian of log2 RMS in overlapping triangular bands, evaluated
// at the target. This lets the existing quadratic search use band errors.
pub(super) fn filters(mags: &[f64], hz: f64) -> Vec<Vector> {
    let mut rows = vec![];
    for j in 0..=14 {
        let f = 250. * j as f64;
        let width = 250f64.max(f * 0.14).max(hz);
        let mut r: Vector = mags
            .iter()
            .enumerate()
            .map(|(i, m)| {
                let distance = ((i + 1) as f64 * hz - f).abs();
                m * m * (1. - distance / width).max(0.)
            })
            .collect();
        let sum = r.iter().sum::<f64>();
        if sum > 1e-12 {
            for x in &mut r {
                *x /= sum;
            }
            rows.push(r);
        }
    }
    let scale = (0.8 * mags.len() as f64 / rows.len().max(1) as f64).sqrt();
    for row in &mut rows {
        for v in row {
            *v *= scale;
        }
    }
    rows
}

fn attack(input: &Samples, last: Option<&Samples>) -> f64 {
    let power = |x: &Samples| x.iter().map(|&v| f64::from(v).powi(2)).sum::<f64>() + 160.;
    last.map_or(1., |p| {
        (0.25 * (power(input) / power(p)).log2()).clamp(0., 1.)
    })
}

fn evaluate(enc: &Encoder, pitch: u8, mags: &[f64], rise: f64) -> (Indices, f64) {
    let (hz, n) = shape(pitch);
    let mask = enc.spectral;
    let mut target: Vector = mags.iter().map(|m| m.log2()).collect();
    center(&mut target);
    let difference = |prediction: Vector| {
        target
            .iter()
            .zip(prediction)
            .map(|(x, y)| x - y)
            .collect::<Vector>()
    };
    let residual = difference(enc.history.prediction_mode(hz, n, 0));
    let other = if mask & 2 != 0 {
        difference(enc.secondary.prediction_mode(hz, n, 2))
    } else {
        residual.clone()
    };
    let shrink = if mask & 8 != 0 {
        0.84 + 0.16 * rise
    } else {
        1.
    };
    let desired: Vector = residual
        .iter()
        .zip(&other)
        .map(|(a, b)| shrink * (0.5 * (a + b)))
        .collect();
    let (prba13, prba47, hoc) = quantize(&desired);
    let mut v = Indices {
        pitch,
        voicing: 0,
        gain: 0,
        prba13,
        prba47,
        hoc,
    };
    experimental::refine(&mut v, &desired, mags);
    let peak = mags.iter().copied().fold(0., f64::max);
    let weights: Vector = mags.iter().map(|&x| 0.2 + (x / peak).sqrt()).collect();
    let rows = if mask & 4 != 0 {
        filters(mags, hz)
    } else {
        vec![]
    };
    let score = |v| {
        let reconstruction = expand(v, n);
        let cost = |goal: &[f64]| {
            let errors: Vector = reconstruction
                .iter()
                .zip(goal)
                .map(|(x, y)| x - shrink * y)
                .collect();
            let line = errors
                .iter()
                .zip(&weights)
                .map(|(e, w)| e * e * w)
                .sum::<f64>()
                / weights.iter().sum::<f64>();
            if rows.is_empty() {
                return line;
            }
            let ratios: Vector = errors.iter().map(|&e| (2. * e).exp2()).collect();
            let pooled = rows
                .iter()
                .map(|r| {
                    let p = r.iter().zip(&ratios).map(|(a, b)| a * b).sum::<f64>()
                        / r.iter().sum::<f64>();
                    (0.5 * p.log2()).powi(2)
                })
                .sum::<f64>()
                / rows.len() as f64;
            0.42 * line + 0.58 * pooled
        };
        if mask & 2 == 0 {
            cost(&residual)
        } else {
            0.5 * (cost(&residual) + cost(&other))
        }
    };
    let mut best = score(v);
    if !rows.is_empty() {
        let mut trial = v;
        experimental::refine_pooled(&mut trial, &desired, mags, &rows);
        let value = score(trial);
        if value < best {
            v = trial;
            best = value;
        }
    }
    (v, best)
}

pub(super) fn select(
    enc: &Encoder,
    base: u8,
    measured: Option<f64>,
    mags: &[f64],
    input: &Samples,
    analyze: impl Fn(u8) -> Vector,
) -> (Indices, Vector) {
    let rise = attack(input, enc.previous.as_ref());
    let penalty = |p| {
        let hz = shape(p).0;
        let steps = 45.368 * (hz / measured.unwrap_or(shape(base).0)).log2();
        if measured.is_some() {
            0.035 * steps.powi(2)
        } else {
            0.003 * steps.powi(2)
        }
    };
    let (mut winner, value) = evaluate(enc, base, mags, rise);
    let mut best = value + penalty(base);
    let mut output = mags.to_vec();
    if enc.spectral & 1 != 0 && mags.iter().any(|&x| x > 1.) {
        for p in base.saturating_sub(1)..=(base + 1).min(119) {
            if p == base {
                continue;
            }
            let trial = analyze(p);
            let (v, cost) = evaluate(enc, p, &trial, rise);
            if cost + penalty(p) < best {
                best = cost + penalty(p);
                winner = v;
                output = trial;
            }
        }
    }
    (winner, output)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;
    #[test]
    fn dual_closed_loop() {
        let mut baseline = NextEncoder::robust(12);
        let mut all: Vec<_> = (0..16).map(NextEncoder::spectral).collect();
        let mut h: Vec<History> = vec![History::default(); 16];
        let mut stream = vec![[0; 160]];
        for j in 0..8 {
            stream.push(std::array::from_fn(|i| {
                let t = (160 * j + i) as f64;
                let phase = 0.081 * t + 0.000023 * t * t;
                ((if j == 4 { 250. } else { 7000. }) * (phase.sin() + 0.42 * (6. * phase).sin()))
                    as i16
            }));
        }
        for i in 0..stream.len() {
            let orig = baseline.encode79(&stream[i], stream.get(i + 1), 0);
            for (mask, enc) in all.iter_mut().enumerate() {
                let v = enc.encode79(&stream[i], stream.get(i + 1), 0);
                assert!(v.protect().is_some());
                assert!(v.pitch.abs_diff(orig.pitch) <= 1);
                if mask & 1 == 0 {
                    assert_eq!(v.pitch, orig.pitch);
                    assert_eq!(v.voicing, orig.voicing);
                }
                if mask == 0 {
                    assert_eq!(orig, v);
                }
                h[mask].update_mode(v, 2);
                if mask & 2 != 0 {
                    assert_eq!(h[mask].log, enc.shadow().log);
                }
            }
        }
    }
    #[test]
    fn bands_and_attack() {
        for p in 0..120 {
            let (hz, n) = shape(p);
            let rows = filters(&vec![1.; n], hz);
            assert!(rows.len() > 8);
            let total = rows
                .iter()
                .map(|r| r.iter().sum::<f64>().powi(2))
                .sum::<f64>();
            assert!((total - 0.8 * n as f64).abs() < 1e-8);
        }
        assert_eq!(attack(&[123; 160], Some(&[123; 160])), 0.);
        assert_eq!(attack(&[900; 160], Some(&[123; 160])), 1.);
    }
}

#[test]
fn pooled_loss_on_synthetic_formants() {
    let mut losses = [0., 0.];
    let mut enc = Encoder::default();
    for p in 0..120 {
        let (hz, n) = shape(p);
        let mags: Vector = (1..=n)
            .map(|i| {
                let f = hz * i as f64;
                let peak = |center: f64, width: f64| (-((f - center) / width).powi(2)).exp();
                0.015 + peak(610., 160.) + 0.4 * peak(1510., 220.) + 0.12 * peak(2640., 180.)
            })
            .collect();
        let mut pair = [0., 0.];
        for (index, mask) in [0, 4].into_iter().enumerate() {
            enc.spectral = mask;
            let (v, _) = evaluate(&enc, p, &mags, 0.);
            let logs = expand(v, n);
            let mut target: Vector = mags.iter().map(|m| m.log2()).collect();
            center(&mut target);
            let line = logs
                .iter()
                .zip(&target)
                .zip(&mags)
                .map(|((z, t), m)| {
                    (z - t).powi(2) * (0.2 + (m / mags.iter().copied().fold(0., f64::max)).sqrt())
                })
                .sum::<f64>();
            let norm = mags
                .iter()
                .map(|m| 0.2 + (m / mags.iter().copied().fold(0., f64::max)).sqrt())
                .sum::<f64>();
            let rows = filters(&mags, hz);
            let band = rows
                .iter()
                .map(|r| {
                    let energy = r
                        .iter()
                        .zip(&logs)
                        .zip(&target)
                        .map(|((w, z), t)| w * (2. * (z - t)).exp2())
                        .sum::<f64>()
                        / r.iter().sum::<f64>();
                    (0.5 * energy.log2()).powi(2)
                })
                .sum::<f64>()
                / rows.len() as f64;
            pair[index] = 0.42 * line / norm + 0.58 * band;
            losses[index] += pair[index];
        }
        assert!(pair[1] <= pair[0] + 1e-10);
    }
    assert!(losses[1] < losses[0]);
    eprintln!(
        "Static synthetic loss, all 120 pitches, original {:.6} pooled {:.6}",
        losses[0] / 120.,
        losses[1] / 120.
    );
}
