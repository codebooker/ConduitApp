//! Independent estimates of spectral shape. All use the same input interval
//! and leave pitch, voicing, raw gain and the decoder state model unchanged.
use super::*;
use next::{Context, energy};

fn window(ctx: &Context, half: usize, pre: f64) -> Vector {
    (0..2 * half)
        .map(|j| {
            let i = 240 - half + j;
            let w = (PI * (j as f64 + 0.5) / (2 * half) as f64).sin();
            w * w * (ctx.x[i] - pre * ctx.x[i - 1])
        })
        .collect()
}

// Autocorrelation normal equations via Levinson recursion. A ridge on
// zero lag and slight radial contraction avoid nearly singular resonances.
fn lpc(ctx: &Context, hz: f64, n: usize, order: usize) -> Vector {
    let pre = 0.94;
    let data = window(ctx, 100, pre);
    if data.iter().all(|&s| s == 0.) {
        return vec![0.; n];
    }
    let mut r: Vector = (0..=order)
        .map(|k| data.iter().zip(&data[k..]).map(|(a, b)| a * b).sum())
        .collect();
    r[0] = 1.00015 * r[0] + 1.;
    let mut a = [0.; 17];
    a[0] = 1.;
    let mut e = r[0];
    for k in 1..=order {
        let c = (-(0..k).map(|i| a[i] * r[k - i]).sum::<f64>() / e).clamp(-0.997, 0.997);
        let old = a;
        for i in 1..=k {
            a[i] += c * old[k - i];
        }
        e *= 1. - c * c;
    }
    (1..=n)
        .map(|j| {
            let phase = 2. * PI * hz * j as f64 / 8000.;
            let (mut re, mut im) = (1., 0.);
            for (i, &v) in a.iter().enumerate().take(order + 1).skip(1) {
                let (s, c) = (phase * i as f64).sin_cos();
                let v = v * 0.986_f64.powi(i as i32);
                re += c * v;
                im += s * v;
            }
            -0.5 * ((re * re + im * im).max(1e-12) * (1. + pre * pre - 2. * pre * phase.cos()))
                .log2()
        })
        .collect()
}
const BINS: usize = 160;
static COSINES: LazyLock<Vec<Vector>> = LazyLock::new(|| {
    (0..49)
        .map(|k| (0..BINS).map(|j| kcos(j, k, BINS)).collect())
        .collect()
});
fn powers(ctx: &Context, hz: f64) -> Vector {
    let half = (12400. / hz).round().clamp(82., 152.) as usize;
    let w = window(ctx, half, 0.);
    (0..BINS)
        .map(|j| energy(&w, 25. * (j as f64 + 0.5)) / (half * half) as f64 + 0.002)
        .collect()
}
fn upper(ctx: &Context, hz: f64, n: usize, iterations: usize) -> Vector {
    let observed: Vector = powers(ctx, hz)
        .into_iter()
        .map(|e| 0.5 * e.log2())
        .collect();
    let mut lifted = observed.clone();
    let count = (0.45 * 8000. / hz).round().clamp(8., 48.) as usize;
    let mut coeff = vec![0.; count];
    for round in 0..iterations {
        for (k, c) in coeff.iter_mut().enumerate() {
            let taper = ((count - k) as f64 / (0.25 * count as f64)).min(1.);
            *c = taper
                * COSINES[k]
                    .iter()
                    .zip(&lifted)
                    .map(|(a, b)| a * b)
                    .sum::<f64>()
                / BINS as f64;
        }
        if round + 1 < iterations {
            for (i, x) in lifted.iter_mut().enumerate() {
                let envelope =
                    coeff[0] + 2. * (1..count).map(|k| coeff[k] * COSINES[k][i]).sum::<f64>();
                *x = observed[i].max(envelope);
            }
        }
    }
    (1..=n)
        .map(|i| {
            let omega = 2. * PI * i as f64 * hz / 8000.;
            coeff[0]
                + 2. * (1..count)
                    .map(|k| coeff[k] * (omega * k as f64).cos())
                    .sum::<f64>()
        })
        .collect()
}

// Pool magnitudes over three rectangular one-period transforms. Fractional
// endpoint weights preserve the period duration without resampling the PCM.
fn cycles(ctx: &Context, hz: f64, n: usize) -> Vector {
    let f = ctx.pitch.unwrap_or(hz).clamp(65., 400.);
    let period = 8000. / f;
    let mut m = vec![0.; n];
    for offset in [-0.75, 0., 0.75] {
        let left = 240. + (offset - 0.5) * period;
        let right = left + period;
        let data: Vector = (left.floor() as usize..right.ceil() as usize)
            .map(|i| {
                let weight = right.min(i as f64 + 1.) - left.max(i as f64);
                weight * ctx.x[i]
            })
            .collect();
        for (i, x) in m.iter_mut().enumerate() {
            *x += energy(&data, (i + 1) as f64 * f) / (period * period);
        }
    }
    m.into_iter().map(|e| 0.5 * (e + 0.01).log2()).collect()
}

fn correction(ctx: &Context, hz: f64, x: &[f64], width: f64) -> Vector {
    let dense = powers(ctx, hz);
    (1..=x.len())
        .map(|i| {
            let center = i as f64 * hz;
            let radius = (width * (100. + 0.12 * center)).max(hz * 1.15);
            let kernel = |f: f64| (1. - (f - center).abs() / radius).max(0.);
            let mut energy = 0.;
            let mut mass = 0.;
            for (j, &p) in dense.iter().enumerate() {
                let w = kernel((j as f64 + 0.5) * 25.);
                energy += p * w;
                mass += w;
            }
            let mut predicted = 0.;
            let mut count = 0.;
            for (j, &m) in x.iter().enumerate() {
                let w = kernel((j + 1) as f64 * hz);
                predicted += (2. * m).exp2() * w;
                count += w;
            }
            0.5 * (energy * count / (mass * predicted)).log2()
        })
        .collect()
}

pub(super) fn adjust(id: u8, x: &mut [f64], hz: f64, ctx: &Context) {
    let n = x.len();
    let (mut d, weight) = match id {
        1..=3 => (
            lpc(ctx, hz, n, if id == 3 { 16 } else { 10 }),
            if id == 1 { 0.35 } else { 0.72 },
        ),
        4..=6 => (
            upper(ctx, hz, n, if id == 6 { 1 } else { 5 }),
            if id == 4 { 0.35 } else { 0.72 },
        ),
        7..=9 => (
            cycles(ctx, hz, n),
            if id == 7 { 0.35 } else { 0.72 } * (0.2 + 0.8 * ctx.strength),
        ),
        10..=12 => (
            correction(ctx, hz, x, if id == 12 { 1.9 } else { 1. }),
            if id == 10 { 0.5 } else { 1. },
        ),
        _ => return,
    };
    center(&mut d);
    if id <= 9 {
        for (delta, &original) in d.iter_mut().zip(x.iter()) {
            *delta -= original;
        }
        if matches!(id, 1 | 4 | 9) {
            d = motion::smooth(&d, hz);
        }
    }
    for (v, z) in x.iter_mut().zip(d) {
        *v += weight * z.clamp(-2., 2.);
    }
    center(x);
}

#[cfg(test)]
mod tests {
    use super::*;
    fn ctx(x: [f64; 480]) -> Context {
        Context {
            x,
            pitch: Some(125.),
            strength: 1.,
            flags: 79,
            refine: 0,
            contour: 12,
        }
    }
    #[test]
    fn cycle_phase() {
        for phase in [0., 0.8, 1.2, 2.5] {
            let x = ctx(std::array::from_fn(|i| {
                let t = i as f64 * 2. * PI / 64.;
                5000. * (t + phase).sin() + 2500. * (4. * t - phase).cos()
            }));
            let m = cycles(&x, 125., 29);
            assert!((m[0] - m[3] - 1.).abs() < 1e-6);
        }
    }
    #[test]
    fn limits() {
        for samples in [
            [0.; 480],
            std::array::from_fn(|i| if i % 2 == 0 { 32767. } else { -32768. }),
        ] {
            let c = ctx(samples);
            for pitch in [0, 35, 65, 87, 119] {
                let (hz, n) = shape(pitch);
                for id in 1..=12 {
                    let mut x = vec![0.; n];
                    adjust(id, &mut x, hz, &c);
                    if samples[0] == 0. {
                        assert!(x.iter().all(|v| v.abs() < 1e-8));
                    }
                    assert!(mean(&x).abs() < 1e-10);
                    assert!(x.iter().all(|v| v.abs() <= 4.));
                }
            }
        }
    }
}
