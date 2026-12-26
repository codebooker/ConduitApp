//! Estimate harmonic amplitudes in pitch phase instead of sample time.
use super::*;
use next::Context;

fn rate(x: &[f64; 480], mid: usize, f: f64) -> (f64, f64) {
    let at = |lag: usize| {
        let start = mid - 48 - lag / 2;
        let (mut a, mut b, mut c) = (1., 1., 0.);
        for j in start..start + 96 {
            let u = x[j] - 0.83 * x[j - 1];
            let v = x[j + lag] - 0.83 * x[j + lag - 1];
            a += u * u;
            b += v * v;
            c += u * v;
        }
        c / (a * b).sqrt()
    };
    let nominal = 8000. / f;
    let mut best = (f, f64::NEG_INFINITY);
    for lag in (nominal * 0.91).floor() as usize..=(nominal * 1.09).ceil() as usize {
        let l = at(lag - 1);
        let m = at(lag);
        let r = at(lag + 1);
        if m < l || m < r {
            continue;
        }
        let frac = (0.5 * (r - l) / (2. * m - l - r).max(1e-9)).clamp(-0.5, 0.5);
        let z = lag as f64 + frac;
        let score = m + 0.25 * frac * (r - l) - 0.13 * ((z / nominal - 1.) / 0.09).powi(2);
        if score > best.1 {
            best = (8000. / z, score);
        }
    }
    best
}

pub(super) fn slope(x: &[f64; 480], f: f64) -> f64 {
    let (left, a) = rate(x, 192, f);
    let (right, b) = rate(x, 288, f);
    let confidence = ((a.min(b) - 0.33) / 0.45).clamp(0., 1.);
    confidence * ((right - left) / 96.).clamp(-0.0012 * f, 0.0012 * f)
}

// Hann support in cycles. For a stationary sinusoidal train, harmonics
// are orthogonal under this taper at integer widths of two cycles or more.
// Multiplication by instantaneous frequency gives the phase-space measure.
fn harmonics(x: &[f64; 480], n: usize, f: f64, df: f64, width: f64, offset: f64) -> Vector {
    let mut re = [0.; 56];
    let mut im = [0.; 56];
    let mut norm = 0.;
    for (j, &sample) in x.iter().enumerate() {
        let t = j as f64 - 240.;
        let u = (t - offset) * (f + 0.5 * df * (t + offset)) / 8000.;
        if u.abs() >= 0.5 * width {
            continue;
        }
        let theta = 2. * PI * u;
        let w = (1. + (theta / width).cos()) * (f + df * t);
        norm += w;
        let (s, c) = theta.sin_cos();
        let (mut a, mut b) = (w * sample, 0.);
        for k in 0..n {
            (a, b) = (a * c - b * s, a * s + b * c);
            re[k] += a;
            im[k] += b;
        }
    }
    (0..n)
        .map(|k| (2. * re[k].hypot(im[k]) / norm).max(0.125))
        .collect()
}

// Isolate local curvature of the log amplitude trajectories. A linear
// ramp through three subwindows has zero correction in every mode.
pub(super) fn stabilize(id: u8, logs: &mut [f64], hz: f64, code: u8, ctx: &Context) {
    let Some(f) = ctx.pitch else {
        return;
    };
    if ctx.strength < 0.35 || code == 16 {
        return;
    }
    let f = f.clamp(65., 400.);
    let n = logs.len();
    let power =
        |start: usize| 256. + ctx.x[start..start + 80].iter().map(|x| x * x).sum::<f64>() / 80.;
    let levels = [120, 160, 200, 240, 280].map(|s| 0.5 * power(s).log2());
    let movement = levels
        .windows(2)
        .map(|x| (x[0] - x[1]).abs())
        .fold(0., f64::max);
    let trust = ((0.88 - movement) / 0.5).clamp(0., 1.) * ctx.strength;
    if trust == 0. || levels[2] < 5. {
        return;
    }
    let df = slope(&ctx.x, f);
    let width = if f > 175. {
        4.
    } else if f > 105. {
        3.
    } else {
        2.
    };
    let [a, b, c] = [-40., 0., 40.].map(|offset| harmonics(&ctx.x, n, f, df, width, offset));
    let mut corr = vec![0.; n];
    for (j, v) in corr.iter_mut().enumerate() {
        let freq = (j + 1) as f64 * hz;
        if !voiced(code as usize, freq) || (id == 3 && freq > 1300.) {
            continue;
        }
        let (left, right) = ((a[j] / b[j]).log2(), (c[j] / b[j]).log2());
        let median = 0f64.clamp(left.min(right), left.max(right));
        let local = 1. / (1. + ((left - right) / 1.25).powi(2));
        let d = match id {
            1 => 0.18 * median,
            2 => 0.11 * (left + right) * local,
            _ => 0.16 * median + 0.06 * (left + right) * local,
        };
        *v = trust * d.clamp(-0.12, 0.12);
    }
    center(&mut corr);
    for (v, d) in logs.iter_mut().zip(corr) {
        *v += d;
    }
}

pub(super) fn adjust(id: u8, logs: &mut [f64], hz: f64, code: u8, ctx: &Context) {
    if (PROFILE[0][code as usize] as u8).count_ones() < 3 {
        return;
    }
    let Some(f) = ctx.pitch else { return };
    let f = f.clamp(65., 400.);
    let n = logs.len();
    let df = slope(&ctx.x, f);
    let power = |start: usize| 1. + ctx.x[start..start + 80].iter().map(|x| x * x).sum::<f64>();
    let rise = (power(240) / power(160)).log2();
    let onset = rise.max((power(160) / power(80)).log2());
    if id == 5 && onset < 1.0 {
        return;
    }
    let width = match id {
        1 | 5 | 6 => 2.,
        2 => 3.,
        3 => 4.,
        _ if rise.abs() > 1.5 || df.abs() > 0.0006 * f => 2.,
        _ if f > 165. => 4.,
        _ => 3.,
    };
    let offset = if id == 5 {
        24. * (rise / 2.).clamp(0., 1.)
    } else {
        0.
    };
    let mut mags = harmonics(&ctx.x, n, f, df, width, offset);
    let mut motion = 0.;
    if matches!(id, 4 | 6 | 8) {
        let left = harmonics(&ctx.x, n, f, df, 2., -40.);
        let right = harmonics(&ctx.x, n, f, df, 2., 40.);
        let mut delta: Vector = left
            .iter()
            .zip(&right)
            .map(|(l, r)| (r / l).log2())
            .collect();
        center(&mut delta);
        let broad = motion::smooth(&delta, hz);
        motion = (broad.iter().map(|x| x * x).sum::<f64>() / n as f64).sqrt();
        for i in 0..n {
            mags[i] = (0.48 * mags[i].powi(2) + 0.26 * (left[i].powi(2) + right[i].powi(2))).sqrt();
        }
    }
    let mut target: Vector = mags.iter().map(|m| m.log2()).collect();
    center(&mut target);
    for (m, &v) in target.iter_mut().zip(logs.iter()) {
        *m -= v;
    }
    if id >= 7 {
        target = motion::smooth(&target, hz);
    }
    let blend = match id {
        5 => 0.62 * ((onset - 1.) / 2.).clamp(0., 1.),
        6 => 0.68 * ((motion - 0.25) / 0.75).clamp(0., 1.),
        8 => 0.62,
        _ => 0.45,
    };
    if blend == 0. {
        return;
    }
    for (i, v) in logs.iter_mut().enumerate() {
        let freq = (i + 1) as f64 * hz;
        if !voiced(code as usize, freq) {
            continue;
        }
        let perceptual = 0.58 + 0.42 * (-((freq - 1600.) / 1450.).powi(2)).exp();
        *v += blend * ctx.strength * perceptual * target[i].clamp(-1.4, 1.4);
    }
    center(logs);
}

#[cfg(test)]
mod tests {
    use super::*;
    fn chirp(f: f64, df: f64, phase: f64) -> [f64; 480] {
        std::array::from_fn(|i| {
            let t = i as f64 - 240.;
            let theta = 2. * PI * t * (f + df * 0.5 * t) / 8000.;
            3200. * (theta + phase).sin()
                + 1700. * (3. * theta - phase).cos()
                + 900. * (7. * theta + phase).cos()
        })
    }
    #[test]
    fn chirp_phase() {
        let mut corrected = 0.;
        let mut fixed = 0.;
        for f in [100., 150., 210.] {
            for df in [-0.0005 * f, 0.0005 * f] {
                for phase in [0., 1., 1.6, 2.4] {
                    let x = chirp(f, df, phase);
                    let actual = slope(&x, f);
                    assert!(actual * df > 0.);
                    for width in [2., 3., 4.] {
                        let test = |rate| {
                            let m = harmonics(&x, 7, f, rate, width, 0.);
                            ((m[6] / 900.).log2()).abs() * 6.0206
                        };
                        assert!(test(df) < 0.015);
                        corrected += test(actual);
                        fixed += test(0.);
                    }
                }
            }
        }
        eprintln!(
            "seventh harmonic mean absolute dB error fixed {:.4} slope {:.4}",
            fixed / 72.,
            corrected / 72.
        );
        assert!(corrected < fixed);
    }
    #[test]
    fn low_voicing_and_limits() {
        for f in [65., 100., 210., 400.] {
            let ctx = Context {
                pitch: Some(f),
                strength: 1.,
                flags: 79,
                refine: 0,
                contour: 12,
                x: chirp(f, 0.0007 * f, 0.3),
            };
            let original = vec![0.; (3701. / f).floor().clamp(10., 56.) as usize];
            for id in 1..=8 {
                for code in [0, 4, 10, 12, 14, 16] {
                    let mut x = original.clone();
                    adjust(id, &mut x, f, code, &ctx);
                    if code >= 12 {
                        assert_eq!(x, original);
                    }
                    assert!(x.iter().all(|z| z.is_finite() && z.abs() < 2.));
                    assert!(mean(&x).abs() < 1e-10);
                }
            }
        }
    }
}

#[cfg(test)]
mod center_checks {
    use super::*;
    #[test]
    fn bypass_attack_and_no_pitch() {
        let mut ctx = Context {
            flags: 79,
            refine: 0,
            contour: 12,
            pitch: Some(125.),
            strength: 1.,
            x: std::array::from_fn(|i| {
                if i < 240 {
                    0.
                } else {
                    5000. * (PI * i as f64 / 32.).cos()
                }
            }),
        };
        for id in 1..=3 {
            let mut v = [0.; 29];
            stabilize(id, &mut v, 125., 0, &ctx);
            assert_eq!(v, [0.; 29]);
        }
        ctx.pitch = None;
        ctx.x.fill(2000.);
        let mut v = [0.; 29];
        stabilize(3, &mut v, 125., 0, &ctx);
        assert_eq!(v, [0.; 29]);
    }
}
