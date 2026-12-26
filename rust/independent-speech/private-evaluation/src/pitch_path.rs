//! Short pitch path with explicit aperiodic states and no added lookahead.
use super::*;

#[derive(Clone, Copy, Default)]
struct Peak {
    f: f64,
    r: f64,
}
impl Peak {
    fn value(self) -> f64 {
        if self.f == 0. {
            return 0.;
        }
        self.r - 0.40 - 0.046 * (200. / self.f).log2()
    }
    fn near(self, f: f64) -> bool {
        self.f > 0. && (self.f / f).log2().abs() < 0.16
    }
}

// Remove the two individual means. Normalize by arithmetic mean power
// so isolated attacks cannot score as perfect repeats solely by scaling.
fn similarity(x: &[f64; 480], mid: usize, lag: usize) -> f64 {
    let start = mid - 72 - lag / 2;
    let mut aa = 0.;
    let mut bb = 0.;
    let mut ab = 0.;
    let mut a = 0.;
    let mut b = 0.;
    for i in start..start + 144 {
        let l = x[i];
        let r = x[i + lag];
        a += l;
        b += r;
        aa += l * l;
        bb += r * r;
        ab += l * r;
    }
    2. * (ab - a * b / 144.) / (aa + bb - (a * a + b * b) / 144. + 144.)
}
fn peaks<const BATCH: bool>(x: &[f64; 480], filtered: &[f64; 480], mid: usize) -> Vec<Peak> {
    let mut corr = [0.; 126];
    if BATCH {
        let [a, b] = [x, filtered].map(|v| dstar_tx::spectrum::correlations::<true>(v, mid));
        for i in 19..126 {
            corr[i] = 0.59 * a[i] + 0.41 * b[i];
        }
    } else {
        for (lag, r) in corr.iter_mut().enumerate().skip(19) {
            *r = 0.59 * similarity(x, mid, lag) + 0.41 * similarity(filtered, mid, lag);
        }
    }
    let mut out = vec![];
    for lag in 20..=124 {
        let (a, b, c) = (corr[lag - 1], corr[lag], corr[lag + 1]);
        if b < 0.21 || b < a || b <= c {
            continue;
        }
        let offset = 0.5 * (c - a) / (2. * b - a - c).max(1e-9);
        out.push(Peak {
            f: 8000. / (lag as f64 + offset),
            r: (b + 0.25 * (c - a) * offset).min(1.),
        });
    }
    out.sort_by(|a, b| b.value().total_cmp(&a.value()));
    out.truncate(6);
    out.push(Peak::default());
    out
}
fn jump(a: f64, b: f64) -> f64 {
    if a == 0. || b == 0. {
        return if a == b { 0. } else { 0.077 };
    }
    let shift = (a / b).log2().abs();
    0.17 * (shift / 0.26).min(1.).powi(2)
}
fn choose<const BATCH: bool>(x: &[f64; 480], prior: Option<f64>) -> [Peak; 3] {
    let pre = std::array::from_fn(|i| x[i] - 0.83 * x[i.saturating_sub(1)]);
    let [left, middle, right] = [148, 240, 332].map(|m| peaks::<BATCH>(x, &pre, m));
    let mut winner = [Peak::default(); 3];
    let mut best = f64::NEG_INFINITY;
    for &a in &left {
        for &b in &middle {
            for &c in &right {
                let mut cost = jump(a.f, b.f) + jump(b.f, c.f);
                if let Some(f) = prior {
                    cost += 0.48 * jump(f, a.f);
                }
                if a.near(b.f) && c.near(b.f) {
                    let curve = (a.f * c.f / (b.f * b.f)).log2();
                    cost += 0.06 * (curve / 0.15).powi(2).min(1.);
                }
                let value = 0.74 * (a.value() + c.value()) + b.value() - cost;
                if value > best {
                    best = value;
                    winner = [a, b, c];
                }
            }
        }
    }
    winner
}
pub(super) fn track(
    x: &[f64; 480],
    prior: Option<f64>,
    original: Option<f64>,
    strength: f64,
    mask: u8,
) -> (Option<f64>, f64) {
    track_impl::<false>(x, prior, original, strength, mask)
}
pub(super) fn track_impl<const BATCH: bool>(
    x: &[f64; 480],
    prior: Option<f64>,
    original: Option<f64>,
    strength: f64,
    mask: u8,
) -> (Option<f64>, f64) {
    let [a, b, c] = choose::<BATCH>(x, prior);
    let mut pitch = original;
    let mut power = strength;
    let support = a.near(b.f) as u8 + c.near(b.f) as u8;
    if mask & 4 != 0 {
        if pitch.is_none() && b.f > 0. && b.r > 0.31 && support == 2 {
            pitch = Some(b.f);
            power = ((b.r - 0.25) * 1.6).clamp(0.12, 0.65);
        } else if pitch.is_some() && b.f == 0. && strength < 0.40 {
            return (None, 0.);
        } else if b.f > 0. && pitch.is_some() && support < 2 {
            power = 0.70 * strength + 0.30 * ((b.r - 0.34) / 0.57).clamp(0., 1.);
        }
    }
    let Some(mut f) = pitch else {
        return (None, 0.);
    };
    if b.f > 0. {
        let distance = (f / b.f).log2().abs();
        let octave = (distance - 1.).abs() < 0.14 || (distance - 3f64.log2()).abs() < 0.12;
        // Brief loss of odd harmonics makes the first and second
        // autocorrelation peaks nearly tied. Keep a supported old track
        // unless the new period wins by a substantial correlation margin.
        let established = prior.is_some_and(|last| (last / f).log2().abs() < 0.16);
        let wins = || {
            let at =
                |freq: f64| similarity(x, 240, (8000. / freq).round().clamp(20., 124.) as usize);
            at(b.f) - at(f) > 0.18
        };
        if mask & 1 != 0 && octave && support >= 1 && b.r > 0.40 && (!established || wins()) {
            f = b.f;
        }
        if mask & 8 != 0 && !octave && support >= 1 {
            if distance < 0.13 {
                f = f.powf(0.30) * b.f.powf(0.70);
            } else if support == 2 && b.r > 0.48 && strength < 0.75 {
                f = b.f;
            }
        }
    }
    if mask & 2 != 0 {
        if a.near(f) && c.near(f) {
            let avg = (a.f * c.f).sqrt();
            let accel = (avg / f).log2().abs();
            let weight = 0.48 * (1. - accel / 0.13).max(0.);
            f *= (avg / f).powf(weight);
        }
        if let Some(last) = prior {
            let shift = (f / last).log2();
            if shift.abs() < 0.032 {
                let center = pitch_center(pitch_index(last).unwrap()).unwrap();
                if (f / center).log2().abs() * 45.368 < 0.71 {
                    f = f.powf(0.62) * center.powf(0.38);
                }
            }
        }
    }
    (Some(f.clamp(65., 400.)), power)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;
    fn wave(hz: f64) -> [f64; 480] {
        std::array::from_fn(|i| {
            let p = 2. * PI * hz * i as f64 / 8000.;
            4000. * (p.sin() + 0.8 * (2. * p).sin() + 0.6 * (3. * p).cos())
        })
    }
    #[test]
    fn ambiguity() {
        for f in [83., 117., 145., 188.] {
            let x = wave(f);
            let fixed = track(&x, Some(f), Some(2. * f), 0.8, 1).0.unwrap();
            assert!((fixed / f - 1.).abs() < 0.01);
            let bridge = track(&x, Some(f), None, 0., 4).0.unwrap();
            assert!((bridge / f - 1.).abs() < 0.01);
        }
        assert_eq!(
            track(&[0.; 480], Some(100.), Some(100.), 0.25, 4),
            (None, 0.)
        );
        let x = wave(240.);
        assert!((track(&x, Some(120.), Some(240.), 0.9, 15).0.unwrap() - 240.).abs() < 1.);
    }
    #[test]
    fn noisy_plateaus() {
        let mut seed = 113u32;
        let mut frames = vec![];
        let mut expected = vec![];
        let mut phase = 0.;
        for i in 0..120 {
            let base = match i / 30 {
                0 => pitch_center(78).unwrap(),
                1 => pitch_center(49).unwrap(),
                2 => pitch_center(61).unwrap(),
                _ => pitch_center(90).unwrap(),
            };
            let hz = base * 2f64.powf(0.49 / 45.368);
            let voiced = i % 30 < 25;
            expected.push(hz);
            let frame: Samples = std::array::from_fn(|_| {
                phase += 2. * PI * hz / 8000.;
                seed = 1664525u32.wrapping_mul(seed).wrapping_add(1013904223);
                let noise = (seed as i32 >> 20) as f64;
                let odd = if (9..12).contains(&(i % 30)) {
                    0.06
                } else {
                    0.72
                };
                let wave = odd * (phase.sin() + 0.6 * (3. * phase).cos())
                    + (2. * phase).sin()
                    + 0.5 * (4. * phase).cos();
                (noise + if voiced { 4100. * wave } else { 0. }) as i16
            });
            frames.push(frame);
        }
        let mut jitter = [0; 16];
        for mask in 0..16 {
            let mut e = NextEncoder::pitch_path(mask);
            let mut prev = 0;
            let (mut gross, mut octave, mut voiced_errors) = (0, 0, 0);
            for (i, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(i + 1), 0);
                let hz = pitch_center(v.pitch).unwrap();
                if i % 30 < 25 {
                    let distance = (hz / expected[i]).log2().abs();
                    gross += usize::from(distance > 0.25);
                    octave += usize::from((distance - 1.).abs() < 0.13);
                    if i % 30 > 0 && v.pitch.abs_diff(prev) == 1 {
                        jitter[mask as usize] += 1;
                    }
                }
                voiced_errors += usize::from((i % 30 < 25) != (v.voicing != 16));
                prev = v.pitch;
            }
            assert_eq!(gross, 0);
            assert_eq!(voiced_errors, 0);
            eprintln!(
                "pitch {mask:02} octave {octave}, gross {gross}, single-step changes {}, voice misses {voiced_errors}",
                jitter[mask as usize]
            );
        }
        assert!(jitter[2] < jitter[0]);
    }
}
