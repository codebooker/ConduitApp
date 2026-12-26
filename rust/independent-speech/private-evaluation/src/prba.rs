//! Exact fixed-HOC joint PRBA search and optional one-frame predictive reranking.
use super::*;

fn coeffs(x: &[f64]) -> [f64; 7] {
    let mut start = 0;
    let mut pairs = [0.; 8];
    for (j, n) in blocks(x.len()).into_iter().enumerate() {
        let c = dct(&x[start..start + n]);
        pairs[j * 2] = c[0] + SQRT_2 * c[1];
        pairs[j * 2 + 1] = c[0] - SQRT_2 * c[1];
        start += n;
    }
    dct(&pairs)[1..].try_into().unwrap()
}

fn vector(v: Indices) -> [f64; 7] {
    let mut c = [0.; 7];
    c[..3].copy_from_slice(&bank(0)[v.prba13 as usize]);
    c[3..].copy_from_slice(&bank(1)[v.prba47 as usize]);
    c
}

#[derive(Default)]
struct Metric {
    linear: [f64; 7],
    gram: [[f64; 7]; 7],
}
impl Metric {
    fn add(&mut self, weight: f64, error: f64, row: [f64; 7]) {
        for i in 0..7 {
            self.linear[i] += 2. * weight * error * row[i];
            for (j, &y) in row.iter().enumerate() {
                self.gram[i][j] += weight * row[i] * y;
            }
        }
    }
    fn partial(&self, start: usize, x: &[f64]) -> f64 {
        x.iter()
            .enumerate()
            .map(|(i, &z)| {
                let k = start + i;
                z * (self.linear[k]
                    + x.iter()
                        .enumerate()
                        .map(|(j, y)| self.gram[k][start + j] * y)
                        .sum::<f64>())
            })
            .sum()
    }
    fn shortlist(&self, original: Indices) -> [(f64, Indices); 12] {
        let mut out = [(f64::INFINITY, original); 12];
        let upper: Vector = bank(1).iter().map(|b| self.partial(3, b)).collect();
        for (i, a) in bank(0).iter().enumerate() {
            let first = self.partial(0, a);
            let cross: [f64; 4] = std::array::from_fn(|k| {
                2. * (a[0] * self.gram[0][k + 3]
                    + a[1] * self.gram[1][k + 3]
                    + a[2] * self.gram[2][k + 3])
            });
            for (j, b) in bank(1).iter().enumerate() {
                let cost = first
                    + upper[j]
                    + cross[0] * b[0]
                    + cross[1] * b[1]
                    + cross[2] * b[2]
                    + cross[3] * b[3];
                if cost < out[11].0 {
                    let pos = out.partition_point(|c| c.0 <= cost);
                    out.copy_within(pos..11, pos + 1);
                    out[pos] = (
                        cost,
                        Indices {
                            prba13: i as u16,
                            prba47: j as u8,
                            ..original
                        },
                    );
                }
            }
        }
        out
    }
}

// Map a 20 ms future frame to the current grid. A constant pitch is only a
// short-term approximation. Suppress this cost for silence or a weak preview.
fn forecast(ctx: &next::Context, hz: f64, n: usize) -> Option<[f64; 7]> {
    let future = &ctx.x[320..];
    let dc = mean(future);
    if future.iter().map(|s| (s - dc).powi(2)).sum::<f64>() < 160. * 32. * 32. {
        return None;
    }
    let mut powers = vec![1.; n];
    for k in 1..=78 {
        let freq = k as f64 * 50.;
        let pos = ((freq / hz) - 1.).clamp(0., (n - 1) as f64);
        let step = 2. * PI * freq / 8000.;
        let coeff = 2. * step.cos();
        let (mut a, mut b) = (0., 0.);
        for (j, s) in future.iter().enumerate() {
            let x = (s - dc) * (PI * (j as f64 + 0.5) / 160.).sin();
            (a, b) = (x + coeff * a - b, a);
        }
        let value = (a * a + b * b - coeff * a * b).max(0.) / 3200.;
        powers[pos.floor() as usize] += value * (1. - pos.fract());
        powers[pos.ceil() as usize] += value * pos.fract();
    }
    let mut logs: Vector = powers.iter().map(|p| 0.5 * p.log2()).collect();
    center(&mut logs);
    Some(coeffs(&logs))
}
fn next_loss(c: [f64; 7], future: &[f64; 7], pred: &[f64; 7]) -> f64 {
    // Predict the next residual coefficients and measure the closest
    // available PRBA split vectors using Parseval's factor of two.
    let goal: [f64; 7] = std::array::from_fn(|i| future[i] - 0.65 * (pred[i] + c[i]));
    let cost = |k: usize, x: &[f64]| {
        bank(k)
            .iter()
            .map(|row| row.iter().zip(x).map(|(a, b)| (a - b).powi(2)).sum::<f64>())
            .fold(f64::INFINITY, f64::min)
    };
    2. * (cost(0, &goal[..3]) + cost(1, &goal[3..]))
}

pub(super) fn select(
    enc: &Encoder,
    v: &mut Indices,
    residual: &[f64],
    mags: &[f64],
    ctx: Option<&next::Context>,
) {
    let n = mags.len();
    let hz = shape(v.pitch).0;
    let basis = &experimental::BASES[n - 10][..7];
    let weights: Vector = {
        let peak = mags.iter().copied().fold(0., f64::max);
        mags.iter().map(|x| 0.2 + (x / peak).sqrt()).collect()
    };
    let mut error = expand(*v, n);
    let old = vector(*v);
    let target = coeffs(residual);
    let mut metric = Metric::default();
    for (j, e) in error.iter_mut().enumerate() {
        *e -= residual[j];
        let row = std::array::from_fn(|i| basis[i][j]);
        for (i, b) in row.iter().enumerate() {
            *e -= old[i] * b;
            if enc.prba & 8 != 0 {
                *e += 0.15 * target[i] * b;
            }
        }
        metric.add(weights[j], *e, row);
    }
    let mut scale = weights.iter().sum::<f64>();
    if enc.prba & 2 != 0 {
        for row in spectral::filters(mags, hz) {
            let dot = |x: &[f64]| x.iter().zip(&row).map(|(a, b)| a * b).sum::<f64>();
            metric.add(1., dot(&error), std::array::from_fn(|i| dot(&basis[i])));
            scale += row.iter().sum::<f64>().powi(2);
        }
    }
    let list = metric.shortlist(*v);
    *v = list[0].1;
    if enc.prba & 4 != 0
        && let Some(future) = ctx.and_then(|c| forecast(c, hz, n))
    {
        let pred = coeffs(&enc.history.prediction_mode(hz, n, 0));
        let mut best = f64::INFINITY;
        for (cost, trial) in list {
            let score = cost + 0.52 * scale * next_loss(vector(trial), &future, &pred);
            if score < best {
                *v = trial;
                best = score;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn exact_pair_matches_direct_expansion() {
        let pitch = 25;
        let (_, n) = shape(pitch);
        let mags: Vector = (0..n)
            .map(|i| 0.2 + (i as f64 * 1.19).sin().abs())
            .collect();
        let mut residual: Vector = mags.iter().map(|m| m.log2()).collect();
        center(&mut residual);
        let (prba13, prba47, hoc) = quantize(&residual);
        let mut v = Indices {
            pitch,
            prba13,
            prba47,
            hoc,
            gain: 0,
            voicing: 0,
        };
        experimental::refine(&mut v, &residual, &mags);
        let orig = v;
        let enc = Encoder {
            prba: 1,
            ..Default::default()
        };
        select(&enc, &mut v, &residual, &mags, None);
        let peak = mags.iter().copied().fold(0., f64::max);
        let score = |t| {
            expand(t, n)
                .iter()
                .enumerate()
                .map(|(i, x)| (0.2 + (mags[i] / peak).sqrt()) * (x - residual[i]).powi(2))
                .sum::<f64>()
        };
        let best = score(v);
        assert!(best <= score(orig) + 1e-10);
        for prba13 in 0..512 {
            for prba47 in 0..128 {
                assert!(
                    score(Indices {
                        prba13,
                        prba47,
                        ..orig
                    }) >= best - 1e-10
                );
            }
        }
    }

    #[test]
    fn projection_and_history() {
        let mut aggregate = [0., 0.];
        let mut changes = 0;
        for pitch in 0..120 {
            let (_, n) = shape(pitch);
            let mags: Vector = (0..n)
                .map(|i| {
                    let f = (i + 1) as f64 * shape(pitch).0;
                    0.02 + (-((f - 450.) / 240.).powi(2)).exp()
                        + 0.3 * (-((f - 1620.) / 300.).powi(2)).exp()
                })
                .collect();
            let mut residual: Vector = mags.iter().map(|m| m.log2()).collect();
            center(&mut residual);
            let (prba13, prba47, hoc) = quantize(&residual);
            let mut v = Indices {
                pitch,
                prba13,
                prba47,
                hoc,
                gain: 0,
                voicing: 0,
            };
            experimental::refine(&mut v, &residual, &mags);
            let orig = v;
            let enc = Encoder {
                prba: 1,
                ..Default::default()
            };
            select(&enc, &mut v, &residual, &mags, None);
            if orig != v {
                changes += 1;
            }
            assert_eq!(orig.hoc, v.hoc);
            let peak = mags.iter().copied().fold(0., f64::max);
            let mut losses = [0., 0.];
            for (j, t) in [orig, v].into_iter().enumerate() {
                let expanded = expand(t, n);
                for (a, b) in coeffs(&expanded).into_iter().zip(vector(t)) {
                    assert!((a - b).abs() < 1e-10);
                }
                losses[j] = expanded
                    .iter()
                    .enumerate()
                    .map(|(i, x)| (0.2 + (mags[i] / peak).sqrt()) * (x - residual[i]).powi(2))
                    .sum::<f64>();
                aggregate[j] += losses[j];
            }
            assert!(losses[1] <= losses[0] + 1e-9);
        }
        eprintln!("Changed {changes}/120 joint decisions, weighted loss {aggregate:?}");
    }
}
