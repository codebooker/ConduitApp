//! Revisit the spectral sampling grid only after a fully unvoiced decision.
use super::*;
use next::{Context, energy};

fn neighboring(ctx: &Context) -> Option<f64> {
    // Offset by 11 ms, retaining enough real samples for every lag.
    let mut y = [0.; 480];
    y[..392].copy_from_slice(&ctx.x[88..]);
    let (hz, s) = next::estimate(&y, None);
    hz.filter(|_| s > 0.48)
}
fn bridge(h: &History, next: Option<f64>) -> f64 {
    let log = |hz: f64| (hz / 100.).log2().clamp(-0.52, 0.8);
    let last = if h.log.is_empty() { 0. } else { log(h.hz) };
    100. * (0.44 * last + 0.32 * next.map_or(0., log)).exp2()
}

// Independent target: 25 Hz samples of full-frame energy after applying
// a shallow taper, partitioned into 14 overlapping bands.
const N: usize = 14;
fn pool(x: impl Iterator<Item = f64>, step: f64) -> [f64; N] {
    let mut out = [0.; N];
    let mut sum = 0.;
    for (k, p) in x.enumerate() {
        let f = (k + 1) as f64 * step;
        let pos = ((f - 150.) / 260.).clamp(0., (N - 1) as f64);
        out[pos.floor() as usize] += p * (1. - pos.fract());
        out[pos.ceil() as usize] += p * pos.fract();
        sum += p;
    }
    out.map(|z| 0.5 * (z / sum.max(1e-10) + 1e-5).log2())
}
fn reference(ctx: &Context) -> [f64; N] {
    let y: [f64; 160] = std::array::from_fn(|i| {
        let w = 0.75 - 0.25 * (2. * PI * (i as f64 + 0.5) / 160.).cos();
        ctx.x[160 + i] * w
    });
    pool((1..=150).map(|i| energy(&y, i as f64 * 25.)), 25.)
}

// A transient or highly aperiodic frame benefits from a target confined
// to its own samples. Blend in power so deep narrow notches do not dominate.
fn local(ctx: &Context, hz: f64, mags: &mut [f64]) {
    let mut noise = ctx.clone();
    noise.strength = 0.;
    noise.pitch = None;
    noise.improve_mags(hz, mags);
    let mut p = vec![0.; mags.len()];
    for k in 1..=3 {
        let y: [f64; 160] =
            std::array::from_fn(|i| ctx.x[160 + i] * (PI * k as f64 * (i + 1) as f64 / 161.).sin());
        for i in 1..=78 {
            let f = i as f64 * 50.;
            let t = (f / hz - 1.).clamp(0., (mags.len() - 1) as f64);
            let value = 4. * energy(&y, f) / (160. * 80.5 * 3.);
            p[t.floor() as usize] += value * (1. - t.fract());
            p[t.ceil() as usize] += value * t.fract();
        }
    }
    for (m, e) in mags.iter_mut().zip(p) {
        *m = (0.30 * *m * *m + 0.70 * e).sqrt().max(0.125);
    }
}
fn score(h: &History, ctx: &Context, pitch: u8, mags: &[f64], target: &[f64; N]) -> (f64, History) {
    let (hz, n) = shape(pitch);
    let mut x: Vector = mags.iter().map(|v| v.log2()).collect();
    center(&mut x);
    predict::adjust(4, &mut x, hz, h, &mut History::default());
    for (z, p) in x.iter_mut().zip(h.prediction_mode(hz, n, 0)) {
        *z -= p;
    }
    let (prba13, prba47, hoc) = quantize(&x);
    let mut v = Indices {
        pitch,
        voicing: 16,
        gain: 0,
        prba13,
        prba47,
        hoc,
    };
    experimental::refine(&mut v, &x, mags);
    let mut air = power::Tracker::default();
    air.air = 2;
    air.mask = 2;
    air.search(&mut v, &x, mags, h, ctx);
    let mut output = h.clone();
    output.update(v);
    let actual = pool(output.log.iter().map(|z| (2. * z).exp2()), hz);
    let value = actual
        .iter()
        .zip(target)
        .map(|(a, b)| (a - b).powi(2))
        .sum::<f64>()
        / N as f64;
    (value, output)
}
pub(super) fn select(
    id: u8,
    original: u8,
    mags: Vector,
    h: &History,
    ctx: &Context,
    analyze: impl Fn(u8) -> Vector,
) -> (u8, Vector) {
    let idx = |f: f64| pitch_index(f).unwrap();
    if mags.iter().all(|&v| v <= 0.125) {
        return (original, mags);
    }
    let preview = if matches!(id, 5 | 7 | 8 | 10) {
        neighboring(ctx)
    } else {
        None
    };
    let transition = bridge(h, preview);
    if !matches!(id, 6..=8) {
        let pitch = match id {
            1..=4 => idx([0., 100., 68., 82., 125.][id as usize]),
            5 | 10 => idx(transition),
            _ => original,
        };
        let mut chosen = if pitch == original {
            mags
        } else {
            analyze(pitch)
        };
        if id >= 9 {
            local(ctx, shape(pitch).0, &mut chosen);
        }
        return (pitch, chosen);
    }
    let target = reference(ctx);
    let mut best = f64::INFINITY;
    let mut result = (original, vec![]);
    let options = [
        original,
        idx(68.),
        idx(82.),
        idx(100.),
        idx(125.),
        idx(transition),
    ];
    for (i, &p) in options.iter().enumerate() {
        if options[..i].contains(&p) || (id == 6 && i == 5) {
            continue;
        }
        let hz = shape(p).0;
        let mut m = if p == original {
            mags.clone()
        } else {
            analyze(p)
        };
        if id == 8 {
            local(ctx, hz, &mut m);
        }
        let mut cost = score(h, ctx, p, &m, &target).0;
        if id >= 7 {
            cost += 0.11 * (hz / transition).log2().powi(2);
        }
        if cost < best {
            result = (p, m);
            best = cost;
        }
    }
    result
}

#[derive(Default)]
pub(super) struct Spacing {
    pub id: u8,
    pub previous_noise: bool,
}

fn stable(ctx: &Context, preview: Option<f64>, previous_noise: bool) -> bool {
    if !previous_noise || preview.is_some() || ctx.strength > 0.32 {
        return false;
    }
    let level = |x: &[f64]| {
        let dc = mean(x);
        (x.iter().map(|v| (v - dc).powi(2)).sum::<f64>() / x.len() as f64 + 1.).log2()
    };
    let now = level(&ctx.x[160..320]);
    now > 8.
        && (level(&ctx.x[80..160]) - now).abs() < 2.5
        && (level(&ctx.x[320..400]) - now).abs() < 2.5
}

impl Spacing {
    pub fn choose(
        &self,
        original: u8,
        mags: Vector,
        h: &History,
        ctx: &Context,
        analyze: impl Fn(u8) -> Vector,
    ) -> (u8, Vector) {
        let idx = |hz| pitch_index(hz).unwrap();
        if mags.iter().all(|&v| v <= 0.125) {
            return (original, mags);
        }
        let next = neighboring(ctx);
        let steady = stable(ctx, next, self.previous_noise);
        if matches!(self.id, 7 | 8) && !steady {
            return select(7, original, mags, h, ctx, analyze);
        }
        let fixed = match self.id {
            2 => Some(110.),
            3 => Some(118.),
            8 => Some(125.),
            _ => None,
        };
        if let Some(f) = fixed {
            let p = idx(f);
            return (p, if p == original { mags } else { analyze(p) });
        }
        let transition = bridge(h, next);
        let prev = if h.log.is_empty() {
            118.
        } else {
            h.hz.clamp(82., 175.)
        };
        let center = match self.id {
            5 => transition,
            9 => {
                prev.powf(0.38)
                    * next.unwrap_or(118.).clamp(82., 175.).powf(0.32)
                    * 118f64.powf(0.30)
            }
            _ => 118.,
        };
        // Estimate the next unvoiced target at a common 118 Hz grid,
        // using only the available frame. No second future frame is read.
        let forecast = (self.id == 10 && steady).then(|| {
            let mut y = ctx.clone();
            y.x[..320].copy_from_slice(&ctx.x[160..]);
            y.x[320..].fill(0.);
            y.pitch = None;
            y.strength = 0.;
            let p = idx(118.);
            let (freq, n) = shape(p);
            let mut m = vec![0.125; n];
            local(&y, freq, &mut m);
            let target = reference(&y);
            (y, m, target, p)
        });
        let target = reference(ctx);
        let options = [
            original,
            idx(100.),
            idx(110.),
            idx(118.),
            idx(125.),
            idx(center),
            idx(transition),
            idx(68.),
            idx(82.),
        ];
        let limit = match self.id {
            5 => 9,
            9 => 7,
            _ => 5,
        };
        let mut best = f64::INFINITY;
        let mut output = (original, vec![]);
        for (i, &p) in options[..limit].iter().enumerate() {
            if options[..i].contains(&p) {
                continue;
            }
            let m = if p == original {
                mags.clone()
            } else {
                analyze(p)
            };
            let (mut cost, state) = score(h, ctx, p, &m, &target);
            let weight = if self.id == 9 && !steady { 0.20 } else { 0.11 };
            cost += weight * (state.hz / center).log2().powi(2);
            if let Some((y, m, t, p)) = &forecast {
                cost += 0.55 * score(&state, y, *p, m, t).0;
            }
            if cost < best {
                best = cost;
                output = (p, m);
            }
        }
        output
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    use next::NextEncoder;
    fn signal(weak: bool) -> Vec<Samples> {
        let mut seed = 51u32;
        let mut prev = 0.;
        (0..if weak { 184 } else { 92 })
            .map(|j| {
                std::array::from_fn(|i| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let n = (seed as i32 >> 20) as f64;
                    let time = (j * 160 + i) as f64 / 8000.;
                    let angle = 2. * PI * (174. * time + 7. * time * time);
                    let periodic =
                        4800. * (angle.sin() + 0.6 * (2. * angle).sin() + 0.5 * (7. * angle).cos());
                    let noise = n - (0.55 + 0.34 * (29. * time).sin()) * prev;
                    prev = n;
                    (match j % 23 {
                        0..=7 => periodic,
                        8..=10 => periodic * 0.5 + noise,
                        11 if i < 70 => 0.05 * noise,
                        12 if i < 65 => 2.8 * noise,
                        _ if weak => {
                            noise
                                + (1100. + 170. * (j % 7) as f64)
                                    * ((12. * angle).sin() + (13. * angle).cos())
                        }
                        _ => noise,
                    }) as i16
                })
            })
            .collect()
    }
    // Integrate harmonic-cell power by true overlap rather than assigning
    // entire harmonics to the nearest test-band center.
    fn bands(grid: f64, values: impl Iterator<Item = f64>) -> [f64; 7] {
        let mut v = [0.; 7];
        for (i, p) in values.enumerate() {
            let f = (i + 1) as f64 * grid;
            for (j, s) in v.iter_mut().enumerate() {
                let a = 500. * j as f64;
                let overlap = (a + 500.).min(f + grid * 0.5) - a.max(f - grid * 0.5);
                *s += p * overlap.max(0.) / grid;
            }
        }
        let total = v.iter().sum::<f64>();
        v.map(|p| 10. * (p / total.max(1e-20) + 1e-5).log10())
    }
    #[test]
    fn unvoiced_noise() {
        assess(false, false)
    }
    #[test]
    fn noise_weak() {
        assess(true, false)
    }
    #[test]
    fn spacing_cases() {
        assess(false, true);
        assess(true, true);
    }
    #[test]
    fn spacing_gate() {
        let mut c = Context {
            x: std::array::from_fn(|i| if i % 2 == 0 { 300. } else { -300. }),
            flags: 79,
            contour: 12,
            refine: 0,
            strength: 0.,
            pitch: None,
        };
        assert!(stable(&c, None, true));
        assert!(!stable(&c, None, false));
        assert!(!stable(&c, Some(180.), true));
        c.x[320..].fill(0.);
        assert!(!stable(&c, None, true));
        c.x.fill(0.);
        assert!(!stable(&c, None, true));
    }
    fn assess(weak: bool, spacing: bool) {
        let frames = signal(weak);
        let mut controls = NextEncoder::air(2);
        let mut all: Vec<_> = (0..=10)
            .map(if spacing {
                NextEncoder::spacing
            } else {
                NextEncoder::noise
            })
            .collect();
        let mut states = vec![History::default(); 11];
        let mut errors = [[0.; 2]; 11];
        let mut counts = [0; 2];
        let mut density = [0; 11];
        let mut jumps = [0.; 11];
        let mut was = false;
        let mut nondefault = 0;
        for (j, frame) in frames.iter().enumerate() {
            let future = frames.get(j + 1);
            let b = controls.encode79(frame, future, 0);
            let uv = b.voicing == 16;
            if uv && b.pitch != pitch_index(100.).unwrap() {
                nondefault += 1;
            }
            let category = if uv {
                Some(0)
            } else if was {
                Some(1)
            } else {
                None
            };
            if let Some(k) = category {
                counts[k] += 1;
            }
            let pcm = frame.map(f64::from);
            let reference = bands(50., (1..=80).map(|i| energy(&pcm, 50. * i as f64)));
            for (i, e) in all.iter_mut().enumerate() {
                let v = e.encode79(frame, future, 0);
                assert!(v.protect().is_some());
                assert_eq!(v.voicing, b.voicing);
                if i == 0 {
                    assert_eq!(v, b);
                }
                if !uv || (!spacing && i == 9) {
                    assert_eq!(v.pitch, b.pitch);
                }
                if uv && spacing && (2..=4).contains(&i) {
                    assert_eq!(v.pitch, pitch_index([0., 0., 110., 118., 125.][i]).unwrap());
                }
                if uv && !spacing && (1..=4).contains(&i) {
                    assert_eq!(v.pitch, pitch_index([0., 100., 68., 82., 125.][i]).unwrap());
                }
                let h = &mut states[i];
                let previous = h.hz;
                h.update(v);
                if uv {
                    density[i] += h.log.len();
                }
                if uv != was && previous > 0. {
                    jumps[i] += (h.hz / previous).log2().abs();
                }
                if let Some(k) = category {
                    let out = bands(h.hz, h.log.iter().map(|v| (2. * v).exp2()));
                    errors[i][k] += out
                        .iter()
                        .zip(reference)
                        .map(|(a, b)| (a - b).powi(2))
                        .sum::<f64>()
                        / 7.;
                }
            }
            was = uv;
        }
        assert!(counts[0] > 24 && counts[1] > 1);
        if spacing {
            assert!(density[2] > density[3] && density[3] > density[4]);
        } else {
            assert!(density[2] > density[1] && density[1] > density[4]);
            assert!(errors[6][0] < errors[0][0]);
            assert!(errors[8][0] < errors[0][0]);
        }
        if weak {
            assert!(nondefault > 0);
        }
        eprintln!(
            "UV and first subsequent frames {counts:?}, nondefault UV pitch count {nondefault}"
        );
        for (i, err) in errors.iter().enumerate() {
            let scores: [f64; 2] = std::array::from_fn(|k| (err[k] / counts[k] as f64).sqrt());
            eprintln!(
                "id {i} avg harmonics {:.1}, cumulative spacing jumps {:.2} octaves, shape error {scores:.3?} dB",
                density[i] as f64 / counts[0] as f64,
                jumps[i]
            );
        }
    }
    #[test]
    fn noise_edges() {
        assert_eq!(bridge(&History::default(), None), 100.);
        for i in 0..120 {
            let h = History {
                log: vec![0.; 10],
                hz: shape(i).0,
                ..Default::default()
            };
            let f = bridge(&h, None);
            assert!((f / 100.).log2().abs() <= (h.hz / 100.).log2().abs());
            assert!(pitch_index(f).is_some());
        }
    }
}
