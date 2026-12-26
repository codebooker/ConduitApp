//! Process independent frequencies in parallel lanes without changing the
//! order of the floating-point operations at any individual frequency.
use std::f64::consts::PI;
use std::sync::LazyLock;

const WIDTH: usize = 8;
type Pair = (f64, f64);
fn phase(f: f64) -> Pair {
    (2. * PI * f / 8000.).sin_cos()
}

fn batch<const HARMONIC: bool>(x: &[f64], angles: &[Pair], out: &mut [f64]) {
    debug_assert!(angles.len() >= out.len());
    for (group, part) in out.chunks_mut(WIDTH).enumerate() {
        let mut c = [0.; WIDTH];
        let mut s = [0.; WIDTH];
        for i in 0..part.len() {
            (s[i], c[i]) = angles[group * WIDTH + i];
        }
        let mut a = [0.; WIDTH];
        let mut b = [0.; WIDTH];
        for &sample in x {
            for i in 0..WIDTH {
                let u = a[i] * c[i];
                let v = b[i] * s[i];
                let r = if HARMONIC {
                    u - v + sample
                } else {
                    sample + u - v
                };
                b[i] = a[i] * s[i] + b[i] * c[i];
                a[i] = r;
            }
        }
        for i in 0..part.len() {
            part[i] = a[i] * a[i] + b[i] * b[i];
        }
    }
}
pub(crate) fn bins<const N: usize>(x: &[f64], step: usize) -> [f64; N] {
    static GRID25: LazyLock<[Pair; 160]> =
        LazyLock::new(|| std::array::from_fn(|i| phase(25. * (i + 1) as f64)));
    static GRID50: LazyLock<[Pair; 80]> =
        LazyLock::new(|| std::array::from_fn(|i| phase(50. * (i + 1) as f64)));
    let grid: &[Pair] = match step {
        25 => &*GRID25,
        50 => &*GRID50,
        _ => unreachable!(),
    };
    let mut out = [0.; N];
    batch::<false>(x, grid, &mut out);
    out
}
pub(crate) fn coherent(x: &[f64], pitch: f64, n: usize) -> [f64; 56] {
    let mut angles = [(0., 0.); 56];
    for (i, z) in angles[..n].iter_mut().enumerate() {
        *z = phase(pitch * (i + 1) as f64);
    }
    let mut out = [0.; 56];
    batch::<false>(x, &angles, &mut out[..n]);
    out
}
pub(super) fn harmonics(x: &[f64], hz: f64, n: usize) -> [f64; 168] {
    let mut angles = [(0., 0.); 168];
    for (i, z) in angles[..3 * n].iter_mut().enumerate() {
        let k = (i / 3 + 1) as f64 + [-0.3, 0., 0.3][i % 3];
        *z = (2. * PI * hz * k / 8000.).sin_cos();
    }
    let mut out = [0.; 168];
    batch::<true>(x, &angles, &mut out[..3 * n]);
    out
}
#[test]
fn exact_bins() {
    for n in [160, 177, 256, 288] {
        let x: Vec<_> = (0..n)
            .map(|i| ((i * 17731) % 65535) as f64 - 32767.)
            .collect();
        for (i, &b) in bins::<159>(&x, 25).iter().enumerate() {
            assert_eq!(
                b.to_bits(),
                crate::next::energy(&x, (i + 1) as f64 * 25.).to_bits()
            );
        }
        for (i, &b) in coherent(&x, 113.4, 56).iter().enumerate() {
            assert_eq!(
                b.to_bits(),
                crate::next::energy(&x, (i + 1) as f64 * 113.4).to_bits()
            );
        }
    }
}

// Four same-parity lags have consecutive starting samples. Moving through
// each window in sample order preserves the original scalar dot products.
pub(crate) fn correlations<const REMOVE_MEAN: bool>(x: &[f64; 480], mid: usize) -> [f64; 126] {
    let n = if REMOVE_MEAN { 144 } else { 160 };
    let mut result = [0.; 126];
    for first in [19usize, 20] {
        for lag in (first..126).step_by(8) {
            let start = mid - n / 2 - lag / 2;
            let left = &x[start - 3..start + n];
            let right = &x[start + lag..start + lag + n + 3];
            let initial = if REMOVE_MEAN { 0. } else { 1. };
            let (mut aa, mut bb, mut ab) = ([initial; 4], [initial; 4], [0.; 4]);
            let (mut a, mut b) = ([0.; 4], [0.; 4]);
            for (first, second) in left.array_windows::<4>().zip(right.array_windows::<4>()) {
                for j in 0..4 {
                    let l = first[3 - j];
                    let r = second[j];
                    a[j] += l;
                    b[j] += r;
                    aa[j] += l * l;
                    bb[j] += r * r;
                    ab[j] += l * r;
                }
            }
            for j in 0..4 {
                let k = lag + 2 * j;
                if k >= 126 {
                    break;
                }
                result[k] = if REMOVE_MEAN {
                    2. * (ab[j] - a[j] * b[j] / 144.)
                        / (aa[j] + bb[j] - (a[j] * a[j] + b[j] * b[j]) / 144. + 144.)
                } else {
                    ab[j] / (aa[j] * bb[j]).sqrt()
                };
            }
        }
    }
    result
}

#[test]
fn exact_pitch_and_context() {
    use crate::{modulation, next, pitch_path};
    for hz in [65., 101.4, 237.7, 327., 392.] {
        let x = std::array::from_fn(|i| {
            let t = 2. * PI * i as f64 * hz / 8000.;
            2200. * t.sin() + 1500. * (2. * t).cos() + (i * 17731 % 453) as f64 - 227.174
        });
        let prior = Some(hz * 0.9);
        let (f, r) = next::estimate(&x, prior);
        assert_eq!((f, r), next::estimate_impl::<true>(&x, prior));
        for m in [1, 9] {
            assert_eq!(
                pitch_path::track(&x, prior, f, r, m),
                pitch_path::track_impl::<true>(&x, prior, f, r, m)
            );
        }
        let ctx = next::Context {
            x,
            pitch: f,
            strength: r,
            flags: 79,
            contour: 0,
            refine: 0,
        };
        assert_eq!(ctx.voicing(hz, r), ctx.voicing_impl::<true>(hz, r));
        let mut a = vec![0.75; ((3701.6 / hz).floor() as usize).clamp(10, 56)];
        let mut b = a.clone();
        ctx.improve_mags(hz, &mut a);
        ctx.improve_mags_impl::<true>(hz, &mut b);
        assert_eq!(a, b);
        assert_eq!(
            modulation::measure(&x[160..320], true),
            modulation::measure_impl::<true>(&x[160..320], true)
        );
    }
}
