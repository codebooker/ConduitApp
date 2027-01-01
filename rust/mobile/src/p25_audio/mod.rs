//! Streaming P25 receive processing. All state belongs to one receive turn.
//! Filter 14 uses a sine-windowed 160 point transform with an 80 sample hop.
mod detect;
mod weights;
use std::{array::from_fn as arr, f64::consts::PI};
use weights::*;
type B = [f64; 16];
type C = (f64, f64);
fn clip(x: f64) -> f64 {
    x.clamp(0., 1.)
}
fn mean(x: &[f64]) -> f64 {
    x.iter().sum::<f64>() / x.len() as f64
}
fn stddev(x: &[f64]) -> f64 {
    let m = mean(x);
    (x.iter().map(|v| (v - m) * (v - m)).sum::<f64>() / x.len() as f64).sqrt()
}
fn db(p: f64) -> f64 {
    10. * p.log10()
}
fn smooth(x: B) -> B {
    arr(|i| 0.6 * x[i] + 0.2 * (x[i.saturating_sub(1)] + x[(i + 1).min(15)]))
}
fn broad(mut x: B) -> B {
    for _ in 0..22 {
        x = smooth(x);
    }
    x
}
fn mul(a: C, b: C) -> C {
    (a.0 * b.0 - a.1 * b.1, a.0 * b.1 + a.1 * b.0)
}
fn power(a: C) -> f64 {
    a.0 * a.0 + a.1 * a.1
}
fn conj(a: C) -> C {
    (a.0, -a.1)
}
// Split even/odd down to five-point leaves. Reuse the forward transform
// for synthesis by conjugating the spectrum and dividing by 160.
fn fft(src: &[C], out: &mut [C], step: usize, roots: &[C; 160]) {
    if out.len() == 5 {
        for (k, o) in out.iter_mut().enumerate() {
            *o = src[0];
            for i in 1..5 {
                let v = mul(src[i * step], roots[(i * k % 5) * 32]);
                o.0 += v.0;
                o.1 += v.1;
            }
        }
        return;
    }
    let (a, b) = out.split_at_mut(out.len() / 2);
    fft(src, a, step * 2, roots);
    fft(&src[step..], b, step * 2, roots);
    for i in 0..a.len() {
        let u = a[i];
        let v = mul(b[i], roots[i * step]);
        a[i] = (u.0 + v.0, u.1 + v.1);
        b[i] = (u.0 - v.0, u.1 - v.1);
    }
}
#[derive(Default, Clone, Copy)]
struct Bin {
    coherence: f64,
    base_gain: f64,
    mask12: f64,
    spec: C,
    step: C,
    local: f64,
    h: f64,
    gain: f64,
    y: f64,
    y2: f64,
    residual: [f64; 5],
    delta: [f64; 5],
    out: [f64; 3],
    z: [f64; 2],
}
fn push<const N: usize>(a: &mut [f64; N], x: f64, first: bool) -> f64 {
    if first {
        a.fill(x);
    }
    let past = mean(a);
    a.rotate_right(1);
    a[0] = x;
    past
}
fn dot(a: &[f64], b: &[f64]) -> f64 {
    debug_assert_eq!(a.len(), b.len());
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}
pub struct Speaker {
    detector: detect::Detector,
    roots: [C; 160],
    window: [f64; 160],
    pub(crate) input: [i16; 80],
    overlap: [f64; 80],
    bins: [Bin; 81],
    reduction: B,
    first: bool,
}
impl Default for Speaker {
    fn default() -> Self {
        Self {
            detector: Default::default(),
            roots: arr(|k| {
                let (s, c) = (-2. * PI * k as f64 / 160.).sin_cos();
                (c, s)
            }),
            window: arr(|k| (PI * (k as f64 + 0.5) / 160.).sin()),
            input: [0; 80],
            overlap: [0.; 80],
            bins: [Bin::default(); 81],
            reduction: [0.; 16],
            first: true,
        }
    }
}
impl Speaker {
    pub fn hop(&mut self, x: &[i16]) -> [i16; 80] {
        let src: [C; 160] = arr(|i| {
            (
                (if i < 80 { self.input[i] } else { x[i - 80] }) as f64 * self.window[i],
                0.,
            )
        });
        self.input.copy_from_slice(x);
        let mut bins = [(0., 0.); 160];
        fft(&src, &mut bins, 1, &self.roots);
        self.filter(&mut bins);
        for k in 1..80 {
            bins[160 - k] = bins[k];
            bins[k] = conj(bins[k]);
        }
        let mut time = [(0., 0.); 160];
        fft(&bins, &mut time, 1, &self.roots);
        arr(|i| {
            let y = self.overlap[i] + time[i].0 * self.window[i] / 160.;
            self.overlap[i] = time[i + 80].0 * self.window[i + 80] / 160.;
            y.round() as i16
        })
    }
    fn filter(&mut self, bins: &mut [C; 160]) {
        let e: B = arr(|i| {
            1. + bins[i * 5..i * 5 + 5]
                .iter()
                .copied()
                .map(power)
                .sum::<f64>()
                / 5.
        });
        let (noise, mut r, act) = self.detector.step(e);
        let nf = mean(&noise[1..14]);
        let inst: B = arr(|i| {
            let bias = (0.238 * (noise[i] - nf)).max(-4.5);
            r[i] += bias;
            db(e[i]) - noise[i] + bias
        });
        let peak: B = arr(|i| inst[i].max(r[i]));
        let mask = smooth(r.map(|x| clip((11. - x) / 9.)));
        let target = broad(arr(|i| {
            let release = clip((peak[i] - 6.) / 4.) * clip((inst[i] - r[i] + 3.) / 3.);
            12. * mask[i] * (1. - release) + 10. * clip((7. - peak[i]) / 4.)
        }));
        let p: B = arr(|i| r[i] + 0.65 * (peak[i] - r[i]));
        let ps = smooth(p);
        let sup = smooth(smooth(inst));
        let target: B = arr(|i| {
            let k = i as f64 / 15.;
            let peak = p[i] + 0.77 * (ps[i] - p[i]);
            let t =
                (target[i] + 4.702 - 1.85 * 0.27) * act * (1. - clip((peak - 4. + 0.5 * k) / 7.));
            let shelf = clip((i as f64 - 1.) / 5.) * clip((14. - sup[i]) / 6.);
            t * (1. - (2.775 * clip((sup[i] - 4.) / 6.) * (1. - 0.732 * k)).min(1.))
                + act * shelf * (1.4 + 0.141 * inst[i].clamp(-1., 5.) * clip((11. - r[i]) / 6.))
        });
        let blur = broad(target);
        let voice = clip((r.into_iter().fold(f64::NEG_INFINITY, f64::max) - 7.) / 6.);
        for i in 0..16 {
            let k = i as f64 / 15.;
            let t = target[i].min(blur[i])
                * (1. - 0.055 * clip((sup[i] - 1.) / 6.))
                * (1. - 0.37 * 0.73 * voice * (1. - k));
            let old = self.reduction[i];
            self.reduction[i] = if t < old {
                t
            } else {
                old + (0.496 - 0.025 * k) * (t - old)
            };
        }
        let local: [f64; 81] = arr(|i| db(1. + power(bins[i])) - noise[band(i)]);
        let spread = stddev(&inst[1..14]);
        let full: B = arr(|i| noise[i] + inst[i]);
        let wide = stddev(&full[1..14]);
        let flat = 1. - clip((wide - 2.2) / 2.);
        let flat2 = clip((5. - spread) / 3.);
        let top = clip((sup[1..14].iter().copied().fold(f64::NEG_INFINITY, f64::max) - 6.) / 7.);
        let air = clip((mean(&inst[8..14]) - 2.) / 5.);
        let flat3 = clip((4. - stddev(&inst[4..14])) / 2.);
        let light = clip((69. - nf) / 10.);
        let mut residual = [0.; 81];
        let mut level = [0.; 81];
        let mut shared = [[0.; 37]; 81];
        for i in 0..81 {
            let b = band(i);
            let k = b as f64;
            let f = i as f64 / 80.;
            let frac = ((i as f64 - 2.) / 5.).clamp(0., 15.) - k;
            let h = sup[b];
            let l = local[i];
            let prev = &mut self.bins[i];
            let high = clip((k - 4.) / 6.);
            let low = 1. - high;
            let mut g =
                self.reduction[b] + frac * (self.reduction[(b + 1).min(15)] - self.reduction[b]);
            let peak = clip((l - 2.) / 7.);
            if self.first {
                prev.local = l;
                prev.h = h;
                prev.spec = bins[i];
            }
            g += act
                * (4.788 * peak * clip((7.476 - h) / 7.)
                    + 2. * clip((k - 6.) / 3.)
                        * clip((l - prev.local - 2.) / 8.)
                        * clip((l - 2.) / 6.)
                        * clip((13. - h) / 6.));
            let rem = l - g;
            let rise = rem - push(&mut prev.residual, rem, self.first);
            let guard = clip((9. - h) / 6.) * clip((k - 4.) / 4.);
            let speech = clip((spread - 1.7) / 4.);
            g += act
                * (guard * 1.3 * clip((rise - 4.) / 10.)
                    + 1.25 * clip((k - 2.) / 5.)
                    + (7. - 10. * speech) * (1. - 1.13 * f) * (1. - 0.85 * clip((h - 4.) / 6.)));
            g = g.max(0.);
            g += act
                * high
                * (0.42
                    + 0.2 * clip((l - 1.) / 7.) * clip((10. - h) / 6.)
                    + 0.25 * clip((rise - 3.) / 8.) * guard);
            g += 1.1
                * clip((nf - 67.) / 5.)
                * act
                * clip((k - 6.) / 5.)
                * clip((rise - 2.) / 7.)
                * clip((12. - h) / 8.);
            let past = push(&mut prev.delta, l - g, self.first);
            let adj = 7. * flat * (1. - 1.3 * f) * (1. - clip((h - 3.) / 6.))
                + clip((8. - wide) / 4.)
                    * clip((nf - 69.) / 4.)
                    * high
                    * 1.6
                    * clip((l - g - past - 1.) / 7.)
                    * clip((10. - h) / 6.)
                + 1.5
                    * ((l - r[b] - 2.) / 7.).clamp(-1., 1.)
                    * clip((14. - h) / 6.)
                    * (1. - 1.4 * f);
            g = (g + act * adj).max(0.);
            let y = l - g;
            prev.base_gain = g;
            if self.first {
                prev.y = y;
                prev.y2 = y;
                prev.gain = g;
            }
            let guard = clip((12. - h) / 7.);
            let sm = clip((7. - wide) / 4.);
            let burst = clip((y - prev.y - 1.) / 9.);
            let relief = clip((g - 3.) / 8.);
            let strong = clip((h - 2.) / 6.);
            let open = clip((prev.gain - prev.base_gain) / 8.);
            let step = mul(bins[i], conj(prev.spec));
            if self.first {
                prev.step = step;
            }
            let cross = mul(step, conj(prev.step));
            let coh = 0.5 + 0.5 * cross.0 / (power(cross).sqrt() + 1e-15);
            prev.coherence = coh;
            let trans = clip((y - 0.5 * (prev.y + prev.y2) - 2.) / 9.);
            let stable = clip((prev.h - 2.) / 6.) * strong;
            let a = [
                high * burst,
                high * peak,
                high * open,
                high * sm,
                high * strong,
                high * top,
                high * flat2,
                high * relief,
                high * clip((y - past) / 8.),
                high * clip((h - prev.h) / 4.),
                low * flat2,
                low * sm,
                low * top,
                low * peak,
                low * strong,
                low * burst,
                low * open,
                low * relief,
                clip((prev.h - h) / 5.),
                clip((h - r[b]) / 5.),
                clip((r[b] - h) / 5.),
                1. - top,
                clip((h - 4.) / 3.) * clip((10. - h) / 3.),
                flat3,
                high * (1. - coh) * peak,
                low * (1. - coh) * peak,
                high * stable,
                low * stable,
                high * clip((g - prev.gain) / 8.),
                low * clip((g - prev.gain) / 8.),
                high * trans * top,
                high * air,
                low * air,
                high * open * (1. - air),
                low * open * (1. - air),
                high * peak * (1. - strong),
                low * peak * (1. - strong),
            ]
            .map(|v| v * guard);
            shared[i] = a;
            g = (g + act * dot(&a, &F11)).max(0.);
            let sparse = clip((l - 0.5 * (local[(i + 80) % 81] + local[(i + 1) % 81])) / 10.);
            let extra = [
                clip((l - g + 14.) / 12.),
                sparse,
                trans,
                peak * coh,
                open * stable,
                1. - air,
            ];
            g = (g + act
                * (light * dot(&a, &F12[..37])
                    + high * guard * dot(&extra, &F12[37..43])
                    + dot(&a, &F12[43..])))
            .max(0.);
            residual[i] = l - g;
            level[i] = g;
            prev.step = step;
            prev.spec = bins[i];
            prev.y2 = prev.y;
            prev.y = y;
        }
        for i in 0usize..81 {
            let b = band(i);
            let high = clip((b as f64 - 4.) / 6.);
            let low = 1. - high;
            let h = sup[b];
            let l = local[i];
            let prev = &mut self.bins[i];
            let mut g = level[i];
            let a = &shared[i];
            let bump = clip((residual[i] - push(&mut prev.out, residual[i], self.first) - 1.) / 8.);
            let nearby = (residual[i.saturating_sub(2)]
                + residual[i.saturating_sub(1)]
                + residual[(i + 1).min(80)]
                + residual[(i + 2).min(80)])
                * 0.25;
            let point = clip((residual[i] - nearby - 1.) / 9.);
            let heavy = clip((nf - 61.) / 9.);
            let guard = clip((12. - h) / 7.);
            let strong = clip((h - 2.) / 6.);
            let stable = clip((prev.h - 2.) / 6.) * strong;
            let open = clip((prev.gain - prev.base_gain) / 8.);
            let peak = clip((l - 2.) / 7.);
            let coh = prev.coherence;
            let un = 1. - coh;
            if self.first {
                prev.mask12 = g;
            }
            let checks = [
                bump,
                point,
                point * bump,
                bump * un,
                point * un,
                bump * (1. - stable),
                bump * guard,
                open * point,
                peak * air,
                stable * coh,
                clip((prev.mask12 - g) / 6.),
                clip((g - prev.mask12) / 6.),
            ];
            prev.mask12 = g;
            g = (g + act
                * (guard * high * (dot(&checks, &F13[..12]) + heavy * dot(&checks, &F13[12..24]))
                    + dot(a, &F13[24..61])
                    + light * dot(a, &F13[61..])))
            .max(0.);
            let z = l - g;
            let jump = clip((z - push(&mut prev.z, z, self.first) - 1.) / 7.);
            let exposed = clip((z + 16.) / 14.);
            let broad = clip((h - prev.h + 1.) / 4.);
            let streak = clip((prev.local - 1.) / 6.) * peak;
            let flags = [
                jump,
                exposed,
                exposed * point,
                jump * point,
                un * jump,
                un * exposed,
                jump * streak,
                jump * broad,
                exposed * stable,
                point * stable,
                open * (1. - broad),
                strong,
                air,
                flat2,
                clip((7. - wide) / 4.),
                top,
                clip((prev.base_gain - 3.) / 8.),
                peak,
                coh,
            ];
            let delta = guard
                * (high * (dot(&flags, &F14[..19]) + light * dot(&flags, &F14[38..57]))
                    + low * (dot(&flags, &F14[19..38]) + light * dot(&flags, &F14[57..76])))
                + dot(a, &F14[76..]);
            let scale = 10f64.powf(-(g + act * delta).max(0.) / 20.);
            bins[i].0 *= scale;
            bins[i].1 *= scale;
            prev.local = l;
            prev.h = h;
            prev.gain = prev.base_gain;
        }
        self.first = false;
    }
}
fn band(i: usize) -> usize {
    (i.saturating_sub(2) / 5).min(15)
}
