//! Shape-only controls. Keep pitch, voicing, raw gain and search weights
//! at the unshifted center of the current 20 ms frame.
use super::*;

// Repeat the same analysis on displaced samples, with pitch held fixed.
// No extra buffering: 80 + the largest half-window (144) fits in 240 samples.
fn shifted(ctx: &next::Context, hz: f64, n: usize, delay: isize) -> Vector {
    let x = std::array::from_fn(|i| ctx.x[(i as isize + delay).clamp(0, 479) as usize]);
    let moved = next::Context { x, ..*ctx };
    let mut m: Vector = (1..=n)
        .map(|k| {
            let step = 2. * PI * hz * k as f64 / 8000.;
            let (mut a, mut b) = (0., 0.);
            for (j, sample) in moved.x[160..320].iter().enumerate() {
                let w = 0.5 - 0.5 * (2. * PI * j as f64 / 160.).cos();
                let (s, c) = (step * j as f64).sin_cos();
                a += w * sample * c;
                b += w * sample * s;
            }
            (a.hypot(b) / 40.).max(0.125)
        })
        .collect();
    moved.improve_mags(hz, &mut m);
    for x in &mut m {
        *x = x.log2();
    }
    center(&mut m);
    m
}
fn at(x: &[f64], index: f64) -> f64 {
    let p = index.clamp(0., (x.len() - 1) as f64);
    x[p.floor() as usize] * (1. - p.fract()) + x[p.ceil() as usize] * p.fract()
}
pub(super) fn smooth(x: &[f64], hz: f64) -> Vector {
    let radius = (360. / hz).ceil() as usize;
    (0..x.len())
        .map(|i| {
            let (mut a, mut b) = (0., 0.);
            for (k, &v) in x
                .iter()
                .enumerate()
                .take(i + radius + 1)
                .skip(i.saturating_sub(radius))
            {
                let w = (1. - i.abs_diff(k) as f64 * hz / 440.).max(0.);
                a += w * v;
                b += w;
            }
            a / b
        })
        .collect()
}

pub(super) fn target(
    id: u8,
    x: &mut [f64],
    hz: f64,
    previous: &[f64],
    history: &History,
    ctx: &next::Context,
) {
    let n = x.len();
    match id {
        1..=3 => {
            let time = [0, -40, 40, 80][id as usize];
            x.copy_from_slice(&shifted(ctx, hz, n, time));
        }
        4 | 5 | 14 | 15 => {
            let early = shifted(ctx, hz, n, -80);
            let late = shifted(ctx, hz, n, 80);
            let next = smooth(&late, hz);
            let last = smooth(&early, hz);
            let now = smooth(x, hz);
            for (i, v) in x.iter_mut().enumerate() {
                let curvature = (0.5 * (next[i] + last[i]) - now[i]).clamp(-1.4, 1.4);
                *v += match id {
                    4 => 0.58 * curvature,
                    5 => -0.58 * curvature,
                    // Bias broad changes toward the synthesis endpoint,
                    // with optional bounded inverse interpolation.
                    14 => 0.78 * (next[i] - now[i]).clamp(-1.5, 1.5),
                    _ => 0.65 * (next[i] - now[i]).clamp(-1.5, 1.5) - 0.42 * curvature,
                };
            }
        }
        6 | 7 => {
            let blurred = smooth(x, hz);
            for (v, b) in x.iter_mut().zip(blurred) {
                *v += if id == 6 { 0.44 } else { -0.44 } * (b - *v).clamp(-1.5, 1.5);
            }
        }
        8 | 9 => {
            let original = x.to_vec();
            let step = if id == 8 { 0.33 } else { -0.33 };
            for (i, v) in x.iter_mut().enumerate() {
                *v = at(&original, i as f64 + step);
            }
        }
        10 | 11 if !previous.is_empty() && previous.len() == history.log.len() => {
            let error: Vector = history
                .log
                .iter()
                .zip(previous)
                .map(|(r, t)| r - t)
                .collect();
            let bias = smooth(&error, history.hz);
            for (i, v) in x.iter_mut().enumerate() {
                let p = (i + 1) as f64 * hz / history.hz - 1.;
                let weight = 1. / (1. + 0.5 * (*v - at(previous, p)).powi(2));
                *v += if id == 10 { 0.55 } else { -0.55 } * weight * at(&bias, p).clamp(-1., 1.);
            }
        }
        12 | 13 => {
            let broad = smooth(&history.prediction_mode(hz, n, 0), hz);
            for (v, p) in x.iter_mut().zip(broad) {
                *v += if id == 12 { -0.15 } else { 0.15 } * p;
            }
        }
        _ => {}
    }
    center(x);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;

    // A synthetic harmonic source with independently moving resonances.
    // The target amplitude is known at every instant, independent of the FFT.
    fn amplitude(f: f64, t: f64) -> f64 {
        let a = 500. + 240. * (2. * PI * 3.2 * t).sin();
        let b = 1700. + 530. * (2. * PI * 2.3 * t).cos();
        let c = 2650. + 170. * (2. * PI * 4.7 * t).sin();
        let peak = |f0: f64, w: f64| 1. / (1. + ((f - f0) / w).powi(2));
        0.012 + peak(a, 130.) + 0.54 * peak(b, 175.) + 0.18 * peak(c, 155.)
    }
    fn signal(i: usize, f0: f64) -> i16 {
        let t = i as f64 / 8000.;
        let raw = (1..=(3700. / f0).floor() as usize)
            .map(|k| {
                let f = f0 * k as f64;
                amplitude(f, t) * (2. * PI * f * t + 0.31 * (k * k) as f64).sin()
            })
            .sum::<f64>();
        let gain = if i % 2400 < 600 { 600. } else { 3700. };
        (raw * gain) as i16
    }
    fn measure<const N: usize>(f0: f64, make: fn(u8) -> NextEncoder) -> [[f64; 2]; N] {
        let frames: Vec<Samples> = (0..48)
            .map(|j| std::array::from_fn(|k| signal(160 * j + k, f0)))
            .collect();
        let mut baseline = vec![];
        let mut scores = [[0.; 2]; N];
        for (id, cost) in scores.iter_mut().enumerate() {
            let mut e = make(id as u8);
            let mut h = History::default();
            for (j, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(j + 1), 0);
                if id == 0 {
                    baseline.push((v.pitch, v.voicing));
                }
                assert_eq!(baseline[j], (v.pitch, v.voicing));
                let old = h.clone();
                h.update(v);
                assert!(h.log.iter().all(|x| x.is_finite()));
                if j < 2 || j + 2 >= frames.len() {
                    continue;
                }
                let t = (j as f64 + 0.5) * 0.02;
                let mut desired: Vector = (1..=h.log.len())
                    .map(|k| amplitude(k as f64 * h.hz, t).log2())
                    .collect();
                center(&mut desired);
                let mut mid: Vector = h
                    .log
                    .iter()
                    .enumerate()
                    .map(|(i, x)| {
                        let p = (i + 1) as f64 * h.hz / old.hz - 1.;
                        0.5 * (x + at(&old.log, p))
                    })
                    .collect();
                center(&mut mid);
                for (slot, actual) in cost.iter_mut().zip([&h.log, &mid]) {
                    *slot += actual
                        .iter()
                        .zip(&desired)
                        .map(|(a, b)| (a - b).powi(2))
                        .sum::<f64>()
                        / desired.len() as f64;
                }
            }
            for c in cost.iter_mut() {
                *c = (*c / 44.).sqrt() * 6.0206;
                assert!(c.is_finite());
            }
        }
        scores
    }
    #[test]
    fn moving_resonances() {
        let mut scores = [[0.; 2]; 16];
        for hz in [90., 125., 170., 220.] {
            for (out, frame) in scores
                .iter_mut()
                .zip(measure::<16>(hz, NextEncoder::motion))
            {
                for (s, c) in out.iter_mut().zip(frame) {
                    *s += 0.25 * c * c;
                }
            }
        }
        for (id, cost) in scores.iter_mut().enumerate() {
            for s in cost.iter_mut() {
                *s = s.sqrt();
            }
            eprintln!(
                "motion {id:02}  center {:.3} dB  midpoint {:.3} dB",
                cost[0], cost[1]
            );
        }
        assert!(scores[2][1] < scores[1][1]);
        assert!(scores[14][1] < scores[0][1] * 0.9);
        assert!(scores[14][0] < scores[0][0]);
        assert!(scores[4][0] < scores[0][0]);
    }

    #[test]
    fn source_estimates() {
        let mut scores = [[0.; 2]; 13];
        for hz in [90., 125., 170., 220.] {
            for (out, frame) in scores
                .iter_mut()
                .zip(measure::<13>(hz, NextEncoder::source))
            {
                for (s, c) in out.iter_mut().zip(frame) {
                    *s += 0.25 * c * c;
                }
            }
        }
        for (id, cost) in scores.iter_mut().enumerate() {
            for s in cost.iter_mut() {
                *s = s.sqrt();
                assert!(s.is_finite());
            }
            eprintln!(
                "source {id:02} center {:.3} midpoint {:.3}",
                cost[0], cost[1]
            );
        }
    }

    #[test]
    fn vowel_resonances() {
        let mut scores = [[0.; 2]; 9];
        for hz in [90., 125., 170., 220.] {
            for (out, frame) in scores.iter_mut().zip(measure::<9>(hz, NextEncoder::vowel)) {
                for (s, c) in out.iter_mut().zip(frame) {
                    *s += 0.25 * c * c;
                }
            }
        }
        for (id, cost) in scores.iter_mut().enumerate() {
            for s in cost.iter_mut() {
                *s = s.sqrt();
                assert!(s.is_finite());
            }
            eprintln!(
                "vowel {id:02} center {:.3} midpoint {:.3}",
                cost[0], cost[1]
            );
        }
    }
}
