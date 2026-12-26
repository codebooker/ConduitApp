//! Compare phase-averaged modulation over seven past frames and the present.
use super::*;
use next::{Context, energy};
use std::collections::VecDeque;
const F: [f64; 13] = [
    175., 325., 475., 650., 840., 1050., 1275., 1500., 1820., 2190., 2620., 3110., 3570.,
];
type Bands = [f64; 13];

fn kernel(f: f64, j: usize) -> f64 {
    let width = 255. + 0.088 * F[j];
    (1. - (f - F[j]).abs() / width).max(0.)
}
type Local = [f64; 4];
fn mid_kernel(f: f64) -> Local {
    [756., 952., 190., 270.].map(|c| (1. - (f - c).abs() / (125. + 0.085 * c)).max(0.))
}
// Test the sign of the proposed change over four staggered measurement
// windows. Predicted frame power is integrated by overlap, not resynthesized.
pub(super) fn accept_shift(
    id: u8,
    pcm: [&Samples; 3],
    base: [[f64; 17]; 3],
    trial: [[f64; 17]; 3],
) -> bool {
    if id == 3 {
        let levels = pcm.map(|x| {
            let a = x.map(f64::from);
            let dc = mean(&a);
            (a.iter().map(|x| (x - dc).powi(2)).sum::<f64>() / 160.).sqrt()
        });
        return levels.iter().all(|&r| r > 85.)
            && levels
                .windows(2)
                .all(|v| v[1] < 1.85 * v[0] && v[0] < 2.5 * v[1]);
    }
    let x: [f64; 480] = std::array::from_fn(|i| pcm[i / 160][i % 160] as f64);
    let mut improvements = [0.; 4];
    for (k, advantage) in improvements.iter_mut().enumerate() {
        let start = 160 - k * 40;
        let (a, b) = measure(&x[start..start + 160], true);
        let (c, d) = measure(&x[start + 160..start + 320], true);
        let u = k as f64 / 4.;
        let loss = |out: &[[f64; 17]; 3]| {
            let mut score = 0.;
            for j in 0..17 {
                let change = if j < 13 {
                    c[j] - a[j]
                } else {
                    d[j - 13] - b[j - 13]
                };
                let y = |i: usize| 0.5 * (256. + u * out[i][j] + (1. - u) * out[i + 1][j]).log2();
                let error = ((y(1) - y(0)) - change).clamp(-1., 1.);
                let w = match j {
                    13 | 14 => 0.15,
                    15 | 16 => 0.10,
                    _ => 0.5 / 13.,
                };
                score += w * error * error;
            }
            score
        };
        *advantage = loss(&base) - loss(&trial);
    }
    if id == 1 {
        mean(&improvements) > 0. && improvements.iter().filter(|&&d| d > 0.).count() >= 3
    } else {
        improvements.iter().all(|&d| d > 0.)
    }
}

// Score three successive overlapping windows at each of four phase
// offsets. The time weighting is the same squared taper as the analysis.
pub(super) fn stagger(
    id: u8,
    pcm: [&Samples; 4],
    base: [[f64; 17]; 4],
    other: [[f64; 17]; 4],
    benefit: f64,
    threshold: f64,
) -> f64 {
    let x: [f64; 640] = std::array::from_fn(|i| pcm[i / 160][i % 160] as f64);
    let mut advantages = [0.; 4];
    let mut broad = [0.; 4];
    let mut upper = [0.; 4];
    for (k, adv) in advantages.iter_mut().enumerate() {
        let earlier = 40 * k;
        let u = (0..earlier)
            .map(|i| {
                let a = PI * (i as f64 + 1.) / 161.;
                a.sin().powi(2) + (2. * a).sin().powi(2)
            })
            .sum::<f64>()
            / 161.;
        let obs: [[f64; 17]; 3] = std::array::from_fn(|t| {
            let start = 160 * (1 + t) - earlier;
            let (a, b) = measure(&x[start..start + 160], true);
            std::array::from_fn(|i| if i < 13 { a[i] } else { b[i - 13] })
        });
        let error = |p: &[[f64; 17]; 4]| {
            let mut sum = 0.;
            let mut general = 0.;
            let mut high = 0.;
            for j in 0..17 {
                let e = |t: usize| {
                    let power = u * p[t][j] + (1. - u) * p[t + 1][j];
                    0.5 * (256. + power).log2() - obs[t][j]
                };
                // Pairwise differences cancel static channel gain.
                let (a, b, c) = (e(0), e(1), e(2));
                let sq = |d: f64| d.clamp(-1., 1.).powi(2);
                let contour = (sq(a - b) + sq(b - c) + sq(a - c)) / 3.;
                let weight = match j {
                    13 | 14 => 0.18,
                    15 | 16 => 0.12,
                    _ => 0.40 / 13.,
                };
                let level = (obs[0][j] + obs[1][j] + obs[2][j]) / 3.;
                let present = ((level - 4.) / 1.8).clamp(0.05, 1.);
                let loss = if id == 3 {
                    0.5 * contour + 0.5 * sq(b - 0.5 * (a + c))
                } else {
                    contour
                };
                sum += weight * present * loss;
                if j < 13 {
                    general += present * loss / 13.;
                    if j >= 10 {
                        high += present * loss / 3.;
                    }
                }
            }
            (sum, general, high)
        };
        let (a, b, c) = error(&base);
        let (x, y, z) = error(&other);
        *adv = a - x;
        broad[k] = b - y;
        upper[k] = c - z;
    }
    let avg = mean(&advantages);
    let worst = advantages.into_iter().fold(f64::INFINITY, f64::min);
    let original = 0.8 * benefit + 0.2 * avg;
    match id {
        1 => original,
        5 => original - 0.055 * (-worst - 0.003).max(0.),
        6 => original - 0.10 * (-mean(&broad)).max(0.) - 0.07 * (-mean(&upper) - 0.002).max(0.),
        7 => {
            // Retain the reference decision unless the staggered switch
            // also has majority support on broad contours at four phases.
            let promote = original > threshold;
            if promote == (benefit > threshold) {
                return original;
            }
            let vote = broad.iter().filter(|&&v| (v > 0.) == promote).count();
            let sign = if promote { 1. } else { -1. };
            if vote >= 3 && sign * mean(&upper) >= -0.003 {
                original
            } else {
                benefit
            }
        }
        2 => 0.75 * benefit + 0.15 * avg + 0.1 * worst,
        3 => benefit + 0.33 * avg.min(0.),
        _ => benefit - 0.22 * (avg - worst),
    }
}

pub(super) fn measure(x: &[f64], mid: bool) -> (Bands, Local) {
    measure_impl::<false>(x, mid)
}
pub(super) fn measure_impl<const BATCH: bool>(x: &[f64], mid: bool) -> (Bands, Local) {
    let mut narrow = [0.; 4];
    let dc = mean(x);
    let mut out = [0.; 13];
    for k in [1., 2.] {
        let y: [f64; 160] =
            std::array::from_fn(|i| (x[i] - dc) * (PI * k * (i as f64 + 1.) / 161.).sin());
        let bins = BATCH.then(|| dstar_tx::spectrum::bins::<79>(&y, 50));
        for j in 1..=79 {
            let f = 50. * j as f64;
            let p = bins.as_ref().map_or_else(|| energy(&y, f), |z| z[j - 1]) / (160. * 80.5);
            if mid && f < 1200. {
                for (a, w) in narrow.iter_mut().zip(mid_kernel(f)) {
                    *a += p * w;
                }
            }
            for (i, z) in out.iter_mut().enumerate() {
                *z += p * kernel(f, i);
            }
        }
    }
    (
        out.map(|v| 0.5 * (v + 256.).log2()),
        narrow.map(|v| 0.5 * (v + 256.).log2()),
    )
}

#[derive(Default, Clone, Copy)]
struct Moments {
    mx: f64,
    my: f64,
    xx: f64,
    yy: f64,
    xy: f64,
    n: f64,
}
impl Moments {
    fn add(&mut self, x: f64, y: f64) {
        self.n += 1.;
        let (dx, dy) = (x - self.mx, y - self.my);
        self.mx += dx / self.n;
        self.my += dy / self.n;
        self.xx += dx * (x - self.mx);
        self.yy += dy * (y - self.my);
        self.xy += dx * (y - self.my);
    }
    fn goal(self, id: u8, x: f64) -> f64 {
        let gain = if id <= 2 {
            1.
        } else {
            ((self.yy + 0.5) / (self.xx + 0.5)).sqrt().clamp(0.72, 1.38)
        };
        self.my + gain * (x - self.mx)
    }
    fn error(mut self, id: u8, x: f64, y: f64) -> f64 {
        let d = (y - self.goal(id, x)).clamp(-2., 2.);
        match id {
            1 | 2 => d * d,
            3 | 4 => d * d / (0.5 + self.yy / self.n),
            _ => {
                self.add(x, y);
                let corr = (self.xy + 0.25) / ((self.xx + 0.25) * (self.yy + 0.25)).sqrt();
                4. * (1. - corr) + 0.12 * d * d
            }
        }
    }
}

#[derive(Clone)]
pub(super) struct Tracker {
    pub(super) measured_input: Option<(Bands, Local)>,
    pub(super) runner: Option<(Indices, f64)>,
    pub(super) third: Option<(Indices, f64)>,
    pub(super) force: Option<Indices>,
    pub(super) beam: u8,
    pub trace: u8,
    pub track: u8,
    pub stable: u8,
    pub shape_mode: u8,
    pub horizon: u8,
    pub mid: u8,
    pub anchor: u8,
    pub upper_mode: u8,
    pub(super) trust: u8,
    disagreement: Bands,
    pub(super) outlook3_share: f64,
    mid_prior: Option<Local>,
    pub(super) mid_history: VecDeque<(Local, Local)>,
    pub(super) mid_future: VecDeque<(Local, Local)>,
    pub(super) capture_mid: bool,
    pub future: VecDeque<(Bands, Bands)>,
    pub secondary_weight: f64,
    alternate: VecDeque<(Bands, Bands)>,
    id: u8,
    pub(super) past: VecDeque<(Bands, Bands)>,
    previous: Option<Bands>,
}
impl Tracker {
    pub fn new(id: u8) -> Self {
        Self {
            id,
            measured_input: None,
            runner: None,
            third: None,
            force: None,
            beam: 0,
            trace: 0,
            track: 0,
            stable: 0,
            shape_mode: 0,
            horizon: 0,
            mid: 0,
            anchor: 0,
            upper_mode: 0,
            trust: 0,
            disagreement: [0.; 13],
            outlook3_share: 0.,
            mid_prior: None,
            mid_history: VecDeque::new(),
            mid_future: VecDeque::new(),
            capture_mid: false,
            future: VecDeque::new(),
            secondary_weight: 0.3,
            alternate: VecDeque::new(),
            past: VecDeque::new(),
            previous: None,
        }
    }
    // Compare the next actual quantization with the last six committed
    // levels, including this branch's quantized current frame.
    pub(super) fn path_loss(&self) -> (f64, f64, f64) {
        fn loss<const N: usize>(past: &VecDeque<([f64; N], [f64; N])>, j: usize) -> f64 {
            let &(a, b) = past.back().unwrap();
            let mut m = Moments::default();
            for (x, y) in past.iter().rev().skip(1).take(6) {
                m.add(x[j], y[j]);
            }
            let (x, y) = &past[past.len() - 2];
            let d = ((b[j] - y[j]) - (a[j] - x[j])).clamp(-1., 1.);
            m.error(5, a[j], b[j]) + 0.22 * d * d
        }
        let mut broad = 0.;
        let mut upper = 0.;
        for j in 0..13 {
            let e = loss(&self.past, j);
            if j >= 10 {
                upper += e / 3.;
            }
            broad += e / 13.;
        }
        let low = (0..4)
            .map(|j| loss(&self.mid_history, j) * if j < 2 { 0.3 } else { 0.2 })
            .sum();
        (broad, low, upper)
    }
    pub(super) fn powers(&self) -> [f64; 17] {
        let mut result = [0.; 17];
        result[..13].copy_from_slice(&self.previous.unwrap());
        result[13..].copy_from_slice(&self.mid_prior.unwrap());
        result
    }
    pub(super) fn check_forecasts(&mut self, scout: &Self, count: usize) {
        // Back from the newest scout estimate: omit later observations
        // and the current frame. Compare only already committed pairs.
        let mut square = [0.; 13];
        let mut bias = [0.; 13];
        let mut norm = 0.;
        for (i, ((a, b), (x, y))) in self
            .past
            .iter()
            .rev()
            .zip(scout.past.iter().rev().skip(count + 1))
            .take(4)
            .enumerate()
        {
            debug_assert_eq!(a, x);
            #[cfg(test)]
            assert_eq!(a, x);
            let w = 0.65f64.powi(i as i32);
            norm += w;
            for j in 0..13 {
                let d = (b[j] - y[j]).clamp(-1.5, 1.5);
                square[j] += w * d * d;
                bias[j] += w * d;
            }
        }
        self.disagreement = square.map(|v| v / norm.max(1.));
        if self.trust == 3 {
            for (k, (_, out)) in self.future.iter_mut().enumerate() {
                for j in 0..13 {
                    out[j] +=
                        (0.42 * 0.60f64.powi(k as i32) * bias[j] / norm.max(1.)).clamp(-0.32, 0.32);
                }
            }
        }
    }
    pub fn select(
        &mut self,
        v: &mut Indices,
        x: &[f64],
        mags: &[f64],
        h: &History,
        ctx: &Context,
        gain: impl Fn(f64) -> u8,
    ) {
        self.runner = None;
        self.third = None;
        let (hz, n) = shape(v.pitch);
        let strong = matches!(self.trace, 1 | 4 | 5);
        let delay = match self.trace {
            2 | 4 => 40,
            3 | 5 => 80,
            _ => match self.id {
                7 | 9 | 10 => 40,
                8 | 11 => 80,
                _ => 0,
            },
        };
        let delay = match self.track {
            1 | 4 | 7 => 40,
            2 | 5 => 80,
            _ => delay,
        };
        let (input, local_in) = self
            .measured_input
            .take()
            .filter(|_| delay == 40 && (self.mid != 0 || self.capture_mid))
            .unwrap_or_else(|| {
                measure(
                    &ctx.x[160 - delay..320 - delay],
                    self.mid != 0 || self.capture_mid,
                )
            });
        let mut local_weight = [0.24; 13];
        let mut narrow_trust = 1.;
        if self.trust == 1 {
            local_weight = self.disagreement.map(|d| 0.24 - 0.15 * d / (d + 0.075));
        }
        if matches!(self.trust, 2 | 4) && !self.future.is_empty() {
            let early = measure(&ctx.x[80..240], false).0;
            let late = measure(&ctx.x[160..320], false).0;
            let movement: Bands = std::array::from_fn(|j| {
                0.5 * ((early[j] - input[j]).powi(2) + (late[j] - input[j]).powi(2))
            });
            if self.trust == 2 {
                local_weight = movement.map(|m| 0.24 - 0.16 * m / (m + 0.10));
            } else {
                let unstable = |j: usize| movement[j] + self.disagreement[j];
                let d = (unstable(0) + unstable(1) + unstable(3) + unstable(4) + unstable(5)) / 5.;
                narrow_trust = 1. - 0.85 * d / (d + 0.14);
            }
        }
        let mut long = [Moments::default(); 4];
        let mut short = [Moments::default(); 4];
        for (i, (a, b)) in self.mid_history.iter().rev().enumerate() {
            for j in 0..4 {
                long[j].add(a[j], b[j]);
                if i < 4 {
                    short[j].add(a[j], b[j]);
                }
            }
        }
        let align_mid = |out: Local| -> Local {
            std::array::from_fn(|i| {
                0.5 * (256. + 0.75 * out[i] + 0.25 * self.mid_prior.map_or(out[i], |p| p[i])).log2()
            })
        };
        // Project the same decoded spectrum into a second analysis clock.
        // Only committed spectra are allowed to enter either history.
        let offset = match self.stable {
            3 => 80,
            4 => 40,
            _ => 0,
        };
        let alt_input = if self.stable == 0 || offset == delay {
            input
        } else {
            measure(&ctx.x[160 - offset..320 - offset], false).0
        };
        let mut alt_stats = [Moments::default(); 13];
        for (a, b) in &self.alternate {
            for j in 0..13 {
                alt_stats[j].add(a[j], b[j]);
            }
        }
        let pred = h.prediction_mode(hz, n, 0);
        let grid: Vec<Bands> = (1..=n)
            .map(|i| std::array::from_fn(|j| kernel(i as f64 * hz, j)))
            .collect();
        let mut stats = [Moments::default(); 13];
        for (a, b) in &self.past {
            for j in 0..13 {
                stats[j].add(a[j], b[j]);
            }
        }
        // The scout's forecast contains only later observations. Never
        // insert these into the live encoder's committed history.
        let mut nearby = [Moments::default(); 13];
        let local_mode = self.horizon >= 3 && !self.future.is_empty();
        if local_mode {
            for (a, b) in self
                .past
                .iter()
                .rev()
                .take(self.future.len() + 1)
                .chain(&self.future)
            {
                for j in 0..13 {
                    nearby[j].add(a[j], b[j]);
                }
            }
        } else if self.horizon != 0 {
            for (a, b) in &self.future {
                for j in 0..13 {
                    stats[j].add(a[j], b[j]);
                }
            }
        }
        let local: Bands = std::array::from_fn(|j| {
            let mut sum = 0.;
            let mut weight = 0.;
            for (k, (a, b)) in self.past.iter().rev().take(3).enumerate() {
                let w = 0.5f64.powi(k as i32);
                sum += w * (b[j] - a[j]);
                weight += w;
            }
            sum / weight.max(1.)
        });
        let linear = self.id >= 10;
        let scale = stats;
        let convert = |x: f64, mean: f64| (x - mean).clamp(-3., 3.).exp2();
        if linear {
            stats = [Moments::default(); 13];
            for (a, b) in &self.past {
                for j in 0..13 {
                    stats[j].add(convert(a[j], scale[j].mx), convert(b[j], scale[j].my));
                }
            }
        }
        let low = self.id.is_multiple_of(2) || self.id >= 7;
        let focus: Bands = std::array::from_fn(|j| {
            let spectral = if low && F[j] > 1500. {
                0.06
            } else if matches!(self.track, 6 | 7) && F[j] > 1500. {
                0.65
            } else {
                1.
            };
            spectral * (0.25 + 0.75 * (stats[j].xx / (stats[j].xx + 0.7)))
        });
        let norm = focus.iter().sum::<f64>();
        let peak = mags.iter().copied().fold(0., f64::max);
        let w: Vector = mags.iter().map(|v| 0.2 + (v / peak).sqrt()).collect();
        let weight = w.iter().sum::<f64>();
        let alternative = |out: Bands| {
            let y: Bands = std::array::from_fn(|j| {
                let old = self.previous.map_or(out[j], |s| s[j]);
                let u = offset as f64 / 160.;
                0.5 * (256. + u * old + (1. - u) * out[j]).log2()
            });
            let loss = (0..13)
                .map(|j| focus[j] * alt_stats[j].error(5, alt_input[j], y[j]))
                .sum::<f64>()
                / norm;
            (loss, y)
        };
        let evaluate = |q| {
            let r = expand(q, n);
            let lines = r
                .iter()
                .zip(x)
                .zip(&w)
                .map(|((a, b), w)| w * (a - b).powi(2))
                .sum::<f64>()
                / weight;
            let reconstructed: Vector = r.iter().zip(&pred).map(|(a, b)| a + b).collect();
            let code = gain(predict::rms(&reconstructed));
            let g = PROFILE[1][code as usize] + 0.5 * h.g;
            let mut out = [0.; 13];
            let mut local_out = [0.; 4];
            for (i, z) in reconstructed.iter().enumerate() {
                let power = (2. * (g + z)).exp2() / (2. * n as f64);
                if (self.mid != 0 || self.capture_mid) && (i + 1) as f64 * hz < 1200. {
                    for (a, w) in local_out.iter_mut().zip(mid_kernel((i + 1) as f64 * hz)) {
                        *a += power * w;
                    }
                }
                for (j, y) in out.iter_mut().enumerate() {
                    *y += grid[i][j] * power;
                }
            }
            let aligned: Bands = std::array::from_fn(|j| {
                let fraction = delay as f64 / 160.;
                let old = self.previous.map_or(out[j], |prev| prev[j]);
                0.5 * (256. + fraction * old + (1. - fraction) * out[j]).log2()
            });
            let cost = if self.past.is_empty() {
                0.
            } else {
                (0..13)
                    .map(|j| {
                        focus[j]
                            * if linear {
                                stats[j].error(
                                    self.id,
                                    convert(input[j], scale[j].mx),
                                    convert(aligned[j], scale[j].my),
                                )
                            } else {
                                let base = stats[j].error(self.id, input[j], aligned[j]);
                                if local_mode {
                                    (1. - local_weight[j]) * base
                                        + local_weight[j]
                                            * nearby[j].error(self.id, input[j], aligned[j])
                                } else if self.trace == 7 {
                                    base + 0.25
                                        * (aligned[j] - input[j] - local[j])
                                            .clamp(-1.5, 1.5)
                                            .powi(2)
                                } else {
                                    base
                                }
                            }
                    })
                    .sum::<f64>()
                    / norm
            };
            (cost, lines, out, aligned, local_out)
        };
        let (start, line, mut raw, mut aligned, mut mid_power) = evaluate(*v);
        let alt_start = if self.stable != 0 {
            alternative(raw).0
        } else {
            0.
        };
        let mut best = start;
        let active = (PROFILE[0][v.voicing as usize] as u8).count_ones() >= 3;
        let weak = self.track == 8 && !active && self.past.len() >= 7 && peak > 32.;
        if self.past.len() >= 4 && (active || weak) {
            let correction: Bands = std::array::from_fn(|j| {
                let target = if linear {
                    scale[j].my
                        + stats[j]
                            .goal(self.id, convert(input[j], scale[j].mx))
                            .clamp(0.125, 8.)
                            .log2()
                } else {
                    stats[j].goal(self.id, input[j])
                };
                let target = if local_mode {
                    (1. - local_weight[j]) * target
                        + local_weight[j] * nearby[j].goal(self.id, input[j])
                } else if self.trace == 7 {
                    0.58 * target + 0.42 * (input[j] + local[j])
                } else {
                    target
                };
                focus[j] * (target - aligned[j]).clamp(-1.2, 1.2)
            });
            let mut bias: Vector = grid
                .iter()
                .map(|row| {
                    row.iter().zip(correction).map(|(a, b)| a * b).sum::<f64>()
                        / row.iter().sum::<f64>().max(0.1)
                })
                .collect();
            center(&mut bias);
            let initial = *v;
            let conservative = self.id >= 9 || weak;
            let coefficients: &[f64] = if conservative {
                &[0.18, 0.39]
            } else if strong {
                &[0.32, 0.72, 1.10]
            } else {
                &[0.32, 0.72]
            };
            let mut alternatives = vec![];
            if self.shape_mode != 0 || self.mid != 0 {
                alternatives.push(initial);
            }
            for &coefficient in coefficients {
                let goal: Vector = x
                    .iter()
                    .zip(&bias)
                    .map(|(a, d)| a + coefficient * d)
                    .collect();
                let mut trial = initial;
                experimental::refine(&mut trial, &goal, mags);
                if trial == initial {
                    continue;
                }
                if (self.shape_mode != 0 || self.mid != 0) && !alternatives.contains(&trial) {
                    alternatives.push(trial);
                }
                let (error, lines, out, y, lp) = evaluate(trial);
                let penalty = if conservative {
                    1.25
                } else if strong {
                    0.32
                } else {
                    0.60
                };
                let cost = error + penalty * (lines - line).max(0.);
                let cost = if self.stable == 0 || self.secondary_weight == 0. {
                    cost
                } else {
                    let excess = penalty * (lines - line).max(0.);
                    let d = alternative(out).0 - alt_start + excess;
                    match self.stable {
                        1 => start + 0.55 * (cost - start) + 0.45 * d,
                        2 => start + (cost - start).max(d),
                        3 => start + 0.55 * (cost - start) + 0.45 * d,
                        4 => cost + 0.7 * d.max(0.),
                        _ => {
                            start
                                + (1. - self.secondary_weight) * (cost - start)
                                + self.secondary_weight * d
                        }
                    }
                };
                let bound = if weak {
                    line * 1.05 + 0.005
                } else {
                    line * 1.25 + 0.04
                };
                if cost < best && lines <= bound {
                    best = cost;
                    mid_power = lp;
                    raw = out;
                    aligned = y;
                    *v = trial;
                }
            }
            if self.mid != 0 {
                let weights = if self.mid == 1 {
                    [1., 1., 0., 0.]
                } else {
                    [1., 1., 0.45, 0.45]
                };
                // Pool power before taking log so that shifting a harmonic
                // between neighboring bands does not cause a false dip.
                let pooled = |z: Local| {
                    let combine =
                        |a: f64, b: f64| 0.5 * (0.5 * ((2. * a).exp2() + (2. * b).exp2())).log2();
                    let m = combine(z[0], z[1]);
                    let l = combine(z[2], z[3]);
                    [m, l, m - l]
                };
                let pool_on = matches!(self.anchor, 1 | 2 | 4);
                let mut both = [Moments::default(); 3];
                let mut recent = [Moments::default(); 3];
                if pool_on {
                    for (k, &(a, b)) in self.mid_history.iter().rev().enumerate() {
                        let (a, b) = (pooled(a), pooled(b));
                        for j in 0..3 {
                            both[j].add(a[j], b[j]);
                            if k < 4 {
                                recent[j].add(a[j], b[j]);
                            }
                        }
                    }
                }
                // Center the four context observations on this frame when
                // forecasts exist. The long history remains strictly causal.
                let incoming = pooled(local_in);
                let prior = pooled(self.mid_history.back().unwrap().0);
                let rise = (incoming[0] - prior[0]).max(incoming[1] - prior[1]);
                let onset = rise > 0.45;
                let bidirectional = !self.mid_future.is_empty() && (self.upper_mode != 3 || onset);
                let causal_short = short;
                let causal_recent = recent;
                if bidirectional {
                    recent = [Moments::default(); 3];
                    short = [Moments::default(); 4];
                    for &(a, b) in self
                        .mid_history
                        .iter()
                        .rev()
                        .take(4 - self.mid_future.len())
                        .chain(&self.mid_future)
                    {
                        for j in 0..4 {
                            short[j].add(a[j], b[j]);
                        }
                        let (a, b) = (pooled(a), pooled(b));
                        for j in 0..3 {
                            recent[j].add(a[j], b[j]);
                        }
                    }
                }
                let score = |out: Local, short: &[Moments; 4], recent: &[Moments; 3]| {
                    let z = align_mid(out);
                    let mut total = 0.;
                    for j in 0..4 {
                        let base = long[j].error(5, local_in[j], z[j]);
                        let cost = if self.mid == 4 {
                            0.65 * base + 0.35 * short[j].error(5, local_in[j], z[j])
                        } else {
                            base
                        };
                        total += weights[j] * cost;
                    }
                    let original = total / weights.iter().sum::<f64>();
                    if !pool_on {
                        return original;
                    }
                    let (a, b) = (pooled(local_in), pooled(z));
                    let err = |j: usize| {
                        0.65 * both[j].error(5, a[j], b[j]) + 0.35 * recent[j].error(5, a[j], b[j])
                    };
                    let combined = if self.anchor == 2 {
                        err(2)
                    } else {
                        0.57 * err(0) + 0.43 * err(1)
                    };
                    let w = if self.anchor == 2 { 0.23 } else { 0.4 };
                    (1. - w) * original + w * combined
                };
                if self.mid >= 3 {
                    let z = align_mid(mid_power);
                    let mut tilt: Vector = (1..=n)
                        .map(|k| {
                            mid_kernel(k as f64 * hz)
                                .iter()
                                .enumerate()
                                .map(|(j, w)| {
                                    w * weights[j]
                                        * (long[j].goal(5, local_in[j]) - z[j]).clamp(-0.8, 0.8)
                                })
                                .sum()
                        })
                        .collect();
                    center(&mut tilt);
                    let goal: Vector = x.iter().zip(tilt).map(|(a, b)| a + 0.55 * b).collect();
                    let mut q = *v;
                    experimental::refine(&mut q, &goal, mags);
                    if !alternatives.contains(&q) {
                        alternatives.push(q);
                    }
                }
                if matches!(self.anchor, 3 | 4) {
                    // The derivative of log band amplitude wrt each log
                    // line amplitude is that line's share of band power.
                    let z = align_mid(mid_power);
                    let mut shape = expand(*v, n);
                    for (a, b) in shape.iter_mut().zip(&pred) {
                        *a += b;
                    }
                    let mut gradient = vec![0.; n];
                    let code = gain(predict::rms(&shape));
                    let g = PROFILE[1][code as usize] + 0.5 * h.g;
                    for (i, a) in shape.iter().enumerate() {
                        let power = (2. * (a + g)).exp2() / (2. * n as f64);
                        for (j, w) in mid_kernel(hz * (i + 1) as f64).into_iter().enumerate() {
                            let partial = 0.75 * power * w / (2. * z[j]).exp2();
                            let goal = 0.65 * long[j].goal(5, local_in[j])
                                + 0.35 * short[j].goal(5, local_in[j]);
                            gradient[i] +=
                                partial * (goal - z[j]).clamp(-0.8, 0.8) * weights[j].sqrt();
                        }
                    }
                    center(&mut gradient);
                    let goal: Vector = x.iter().zip(gradient).map(|(a, b)| a + 0.76 * b).collect();
                    let mut q = *v;
                    experimental::refine(&mut q, &goal, mags);
                    if !alternatives.contains(&q) {
                        alternatives.push(q);
                    }
                }
                let original = *v;
                let upper = |a: Bands| {
                    (10..13)
                        .map(|j| stats[j].error(5, input[j], a[j]))
                        .sum::<f64>()
                };
                let bound = upper(aligned) + if self.mid >= 3 { 0.015 } else { 0.065 };
                // Protect against upper-band jumps that may be cheap under
                // long-term correlation alone. Compare changes to Track 7
                // under the current live history, before low-band reranking.
                let (a, b) = self.past.back().unwrap();
                let movement = (incoming[0] - prior[0])
                    .abs()
                    .max((incoming[1] - prior[1]).abs());

                let steady = movement < 0.3;
                let (target_weight, protection) = match self.upper_mode {
                    1 => (0.23, 0.065),
                    2 => (0.32, 0.12),
                    3 if onset => (0.34, 0.15),
                    4 if steady => (0.15, 0.24),
                    4 => (0.27, 0.065),
                    _ => (0.19, 0.),
                };
                let guard = |out: Bands| -> f64 {
                    (10..13)
                        .map(|j| {
                            let change = (out[j] - b[j]) - (input[j] - a[j]);
                            let jump = change.clamp(-1., 1.).powi(2);
                            let weight = ((input[j] - 4.) / 2.).clamp(0.1, 1.);
                            let past = stats[j].error(5, input[j], out[j]) + 0.4 * jump;
                            if bidirectional && let Some((x1, y1)) = self.future.front() {
                                let next = (y1[j] - out[j]) - (x1[j] - input[j]);
                                let projected = nearby[j].error(5, input[j], out[j])
                                    + 0.4 * next.clamp(-1., 1.).powi(2);
                                weight * (0.5 * past + 0.5 * projected)
                            } else {
                                weight * past
                            }
                        })
                        .sum::<f64>()
                        / 3.
                };
                let guard_start = if protection > 0. { guard(aligned) } else { 0. };
                // Outlook 2 and 3 have the same proposals, eligibility and
                // primary cost. Only the modulation and guard terms differ.
                let adjustment = |p: Local, jump: f64| {
                    let mut value = score(p, &short, &recent);
                    if self.trust == 4 {
                        value = narrow_trust * value
                            + (1. - narrow_trust) * score(p, &causal_short, &causal_recent);
                    }
                    let own = target_weight * value + protection * jump;
                    if self.outlook3_share == 0. {
                        return own;
                    }
                    let other = if onset {
                        0.34 * value + 0.15 * jump
                    } else {
                        0.19 * score(p, &causal_short, &causal_recent)
                    };
                    (1. - self.outlook3_share) * own + self.outlook3_share * other
                };
                let mut minimum = best + adjustment(mid_power, 0.);
                let mut second = (original, f64::INFINITY);
                let mut third = second;
                if self.beam == 4 {
                    // Recombine the two broad spectral fields independently.
                    // Hold detail coefficients fixed for these extra proposals.
                    for i in 0..alternatives.len() {
                        let q = alternatives[i];
                        for extra in [
                            Indices {
                                prba13: q.prba13,
                                ..original
                            },
                            Indices {
                                prba47: q.prba47,
                                ..original
                            },
                        ] {
                            if !alternatives.contains(&extra) {
                                alternatives.push(extra);
                            }
                        }
                    }
                }
                for q in alternatives.iter().copied() {
                    if q == original {
                        continue;
                    }
                    let (e, l, out, y, lp) = evaluate(q);
                    let primary = e + 0.60 * (l - line).max(0.);
                    if primary > best + 0.009 || l > line * 1.25 + 0.04 || upper(y) > bound {
                        continue;
                    }
                    let jump = if protection > 0. {
                        (guard(y) - guard_start).max(0.)
                    } else {
                        0.
                    };
                    let merit = if self.outlook3_share == 0. {
                        primary + target_weight * score(lp, &short, &recent) + protection * jump
                    } else {
                        primary + adjustment(lp, jump)
                    };
                    if merit < minimum {
                        third = second;
                        second = (*v, minimum);
                        minimum = merit;
                        mid_power = lp;
                        raw = out;
                        aligned = y;
                        *v = q;
                    } else if merit < second.1 {
                        third = second;
                        second = (q, merit);
                    } else if merit < third.1 {
                        third = (q, merit);
                    }
                }
                if self.beam != 0 && second.1.is_finite() {
                    self.runner = Some((second.0, second.1 - minimum));
                }
                if self.beam == 4 && third.1.is_finite() {
                    self.third = Some((third.0, third.1 - minimum));
                }
                if let Some(q) = self.force.take() {
                    let (_, _, out, y, lp) = evaluate(q);
                    *v = q;
                    raw = out;
                    aligned = y;
                    mid_power = lp;
                }
            }
            if self.shape_mode != 0 && alternatives.len() > 1 {
                let mode = self.shape_mode;
                let (a, b) = self.past.back().unwrap();
                // Compare pairs of bands a few hundred Hz apart. A uniform
                // gain error cancels. Penalize artificial shape changes only
                // where the input profile itself is locally stationary.
                let shape_cost = |y: Bands| {
                    let mut sum = 0.;
                    let mut norm = 0.;
                    for j in 0..11 {
                        let k = j + 2;
                        let target = input[j] - input[k];
                        let residual = y[j] - y[k] - target;
                        let motion = target - (a[j] - a[k]);
                        let previous = b[j] - b[k] - (a[j] - a[k]);
                        let delta = residual - previous;
                        let w = if mode == 1 && F[k] > 1500. { 0.12 } else { 1. };
                        let cost = match mode {
                            1 | 2 => residual.clamp(-1.5, 1.5).powi(2),
                            3 => delta.clamp(-1.5, 1.5).powi(2) / (1. + 6. * motion.powi(2)),
                            _ => {
                                0.6 * residual.clamp(-1.5, 1.5).powi(2)
                                    + 0.4 * delta.clamp(-1.5, 1.5).powi(2)
                                        / (1. + 6. * motion.powi(2))
                            }
                        };
                        sum += w * cost;
                        norm += w;
                    }
                    sum / norm
                };
                let original = *v;
                if mode == 5 {
                    for i in 0..alternatives.len() {
                        let proposal = alternatives[i];
                        for trial in [
                            Indices {
                                prba13: proposal.prba13,
                                ..original
                            },
                            Indices {
                                prba47: proposal.prba47,
                                ..original
                            },
                            Indices {
                                prba13: proposal.prba13,
                                prba47: proposal.prba47,
                                ..original
                            },
                        ] {
                            if !alternatives.contains(&trial) {
                                alternatives.push(trial);
                            }
                        }
                    }
                }
                let weight = if mode == 5 { 0.10 } else { 0.19 };
                let mut minimum = best + weight * shape_cost(aligned);
                for trial in alternatives {
                    if trial == original {
                        continue;
                    }
                    let (error, lines, out, y, lp) = evaluate(trial);
                    let primary = error + 0.60 * (lines - line).max(0.);
                    if lines > line * 1.25 + 0.04
                        || primary > best + if mode == 5 { 0.003 } else { 0.012 }
                    {
                        continue;
                    }
                    let score = primary + weight * shape_cost(y);
                    if score < minimum {
                        minimum = score;
                        mid_power = lp;
                        raw = out;
                        aligned = y;
                        *v = trial;
                    }
                }
            }
        }
        if self.mid != 0 || self.capture_mid {
            if self.mid_history.len() == 13 {
                self.mid_history.pop_front();
            }
            self.mid_history.push_back((local_in, align_mid(mid_power)));
            self.mid_prior = Some(mid_power);
        }
        if self.stable != 0 {
            let second = alternative(raw).1;
            let limit = if self.stable >= 4 { 4 } else { 13 };
            if self.alternate.len() == limit {
                self.alternate.pop_front();
            }
            self.alternate.push_back((alt_input, second));
        }
        self.previous = Some(raw);
        let capacity = if matches!(self.track, 3..=5) {
            19
        } else if self.trace == 6 {
            13
        } else {
            7
        };
        if self.past.len() == capacity {
            self.past.pop_front();
        }
        self.past.push_back((input, aligned));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use next::NextEncoder;
    use receive::Receiver;

    #[test]
    fn offsets() {
        let mut m = Moments::default();
        for i in 1..=7 {
            m.add(i as f64, i as f64 + 2.);
        }
        for id in 1..=8 {
            assert!(m.error(id, 8., 10.).abs() < 1e-12);
            assert!(m.error(id, 8., 9.) > 0.);
        }
    }
    fn reference(x: &[i16]) -> [f64; 7] {
        let samples: Vector = x.iter().map(|&v| v as f64).collect();
        let mut out = [0.; 7];
        for i in 1..=70 {
            out[(i - 1) / 10] += energy(&samples, 50. * i as f64);
        }
        out.map(f64::sqrt)
    }
    #[test]
    fn dynamic() {
        benchmark(false, false, 1.);
    }
    #[test]
    fn trace_dynamic() {
        benchmark(true, false, 1.);
        benchmark(true, false, 1.63);
    }
    #[test]
    fn track_dynamic() {
        benchmark(true, true, 1.);
        benchmark(true, true, 1.63);
    }
    #[test]
    fn track_unvoiced() {
        let mut rng = 179u32;
        let frames: Vec<Samples> = (0..88)
            .map(|j| {
                std::array::from_fn(|i| {
                    rng = rng.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (rng as i32 >> 19) as f64;
                    let t = (160 * j + i) as f64 / 8000.;
                    (match j % 22 {
                        0..=11 => noise * (0.95 + 0.7 * (30. * t).sin()),
                        12..=18 => noise + 4700. * (t * 810.).sin(),
                        _ => 0.,
                    }) as i16
                })
            })
            .collect();
        let mut base = NextEncoder::trace(6);
        let mut e = NextEncoder::track(8);
        let mut count = 0;
        let mut first = None;
        for (j, x) in frames.iter().enumerate() {
            let a = base.encode79(x, frames.get(j + 1), 0);
            let b = e.encode79(x, frames.get(j + 1), 0);
            assert_eq!((a.pitch, a.voicing), (b.pitch, b.voicing));
            if j < 7 {
                assert_eq!(a, b);
            }
            if a != b {
                count += 1;
                if first.is_none() {
                    first = Some((j, a.voicing));
                }
            }
        }
        eprintln!("weak trial changed {count}, first frame and voice index {first:?}");
        assert!(count > 0);
    }
    fn dynamic_signal(speed: f64) -> Vec<Samples> {
        let frames: Vec<Samples> = (0..92)
            .map(|j| {
                std::array::from_fn(|k| {
                    let t = (j * 160 + k) as f64 / 8000.;
                    let f1 = 540. + 185. * (17. * t * speed).sin();
                    let f2 = 1370. + 360. * (24. * t * speed).cos();
                    let phase = 2. * PI * (122. * t + 5. * t * t);
                    let gain = 1150. * (1. + 0.42 * (13. * t).sin());
                    (gain
                        * (1..=26)
                            .map(|k| {
                                let f = k as f64 * (122. + 10. * t);
                                let peak = |center: f64| 1. / (1. + ((f - center) / 128.).powi(2));
                                (0.10 + peak(f1) + 0.84 * peak(f2))
                                    * (k as f64 * phase + 0.23 * (k * k) as f64).sin()
                            })
                            .sum::<f64>()) as i16
                })
            })
            .collect();
        frames
    }
    #[test]
    fn trust_offsets() {
        offset_test::<5>(horizon::Horizon::trust);
    }
    #[test]
    fn beam_offsets() {
        offset_test::<4>(horizon::Horizon::beam);
    }
    #[test]
    fn branch_offsets() {
        offset_test::<4>(horizon::Horizon::branch);
    }
    #[test]
    fn shift_offsets() {
        offset_test::<4>(horizon::Horizon::shift);
    }
    #[test]
    fn stagger_offsets() {
        offset_test::<5>(horizon::Horizon::stagger);
    }
    #[test]
    fn center_offsets() {
        offset_test::<4>(horizon::Horizon::center);
    }
    #[test]
    fn margin_offsets() {
        offset_test::<4>(horizon::Horizon::margin);
    }
    fn offset_test<const N: usize>(make: fn(u8) -> Option<horizon::Horizon>) {
        compare_offsets::<N>(make, N);
    }
    #[test]
    fn joint_offsets() {
        compare_offsets::<5>(horizon::Horizon::joint, 3);
    }
    #[test]
    fn adapt_offsets() {
        compare_offsets::<4>(horizon::Horizon::adapt, 0);
    }
    #[test]
    fn period_offsets() {
        compare_offsets::<4>(horizon::Horizon::period, 0);
    }
    fn compare_offsets<const N: usize>(
        make: fn(u8) -> Option<horizon::Horizon>,
        fixed_voice: usize,
    ) {
        for speed in [1., 1.63] {
            let signal = dynamic_signal(speed);
            let mut sums = [0.; N];
            let mut worst = [1f64; N];
            for k in [0, 40, 80, 120] {
                let frames = &signal.as_flattened()[k..].as_chunks::<160>().0[..91];
                let mut baseline = vec![];
                for id in 0..N {
                    let mut h = make(id as u8).unwrap();
                    let mut codes = vec![];
                    for (i, &s) in frames.iter().enumerate() {
                        codes.extend(h.push(s));
                        assert_eq!(codes.len(), i.saturating_sub(2));
                    }
                    codes.extend(h.finish());
                    assert_eq!(codes.len(), frames.len());
                    if id == 0 {
                        baseline = codes.clone();
                    }
                    let mut rx = Receiver::combined(256, 0.).unwrap();
                    let mut samples = vec![];
                    for (b, v) in baseline.iter().zip(codes) {
                        assert_eq!(b.pitch, v.pitch);
                        if id < fixed_voice {
                            assert_eq!(b.voicing, v.voicing);
                        }
                        assert!(v.protect().is_some());
                        samples.extend(rx.decode(Some(v)));
                    }
                    let mut m = [Moments::default(); 7];
                    for (i, x) in frames.iter().enumerate().take(90).skip(6) {
                        let a = reference(x);
                        let b = reference(&samples[i * 160 + 40..i * 160 + 200]);
                        for j in 0..7 {
                            m[j].add(a[j], b[j]);
                        }
                    }
                    let r = mean(&m.map(|v| v.xy / (v.xx * v.yy).sqrt()));
                    assert!(r.is_finite());
                    sums[id] += 0.25 * r;
                    worst[id] = worst[id].min(r);
                }
            }
            eprintln!("offset test speed {speed} avg {sums:.5?} min {worst:.5?}");
        }
    }
    #[test]
    fn mid_dynamic() {
        target_test(false, false, false);
    }
    #[test]
    fn anchor_dynamic() {
        target_test(true, false, false);
    }
    #[test]
    fn upper_dynamic() {
        target_test(false, true, false);
    }
    #[test]
    fn outlook_dynamic() {
        target_test(false, false, true);
    }
    fn target_test(anchor: bool, upper: bool, outlook: bool) {
        for speed in [1., 1.63] {
            let frames = dynamic_signal(speed);
            let mut base = if upper {
                NextEncoder::upper(0)
            } else if anchor {
                NextEncoder::mid(4)
            } else {
                NextEncoder::track(7)
            };
            let control: Vec<_> = if outlook {
                let mut h = horizon::Horizon::new(4).unwrap();
                let mut codes: Vec<_> = frames.iter().filter_map(|s| h.push(*s)).collect();
                codes.extend(h.finish());
                codes
            } else {
                frames
                    .iter()
                    .enumerate()
                    .map(|(i, x)| base.encode79(x, frames.get(i + 1), 0))
                    .collect()
            };
            for id in 0..=if outlook {
                3
            } else if anchor {
                5
            } else {
                4
            } {
                let mut e = if upper {
                    NextEncoder::upper(id)
                } else {
                    NextEncoder::mid(id)
                };
                let mut codes = vec![];
                if anchor || outlook {
                    let mut h = if outlook {
                        horizon::Horizon::outlook(id).unwrap()
                    } else {
                        horizon::Horizon::anchor(id).unwrap()
                    };
                    let extra = if outlook || id == 5 { 2 } else { 0 };
                    for (i, &s) in frames.iter().enumerate() {
                        codes.extend(h.push(s));
                        assert_eq!(codes.len(), i.saturating_sub(extra));
                    }
                    codes.extend(h.finish());
                    assert_eq!(codes.len(), frames.len());
                }
                let mut rx = Receiver::combined(256, 0.).unwrap();
                let mut pcm = vec![];
                let mut changes = 0;
                for (i, x) in frames.iter().enumerate() {
                    let v = if anchor || outlook {
                        codes[i]
                    } else {
                        e.encode79(x, frames.get(i + 1), 0)
                    };
                    let b = control[i];
                    if id == 0 {
                        assert_eq!(b, v);
                    }
                    assert_eq!((b.pitch, b.voicing), (v.pitch, v.voicing));
                    changes += usize::from(v != b);
                    pcm.extend(rx.decode(Some(v)));
                }
                let mut m = [Moments::default(); 6];
                let features = |x: &[i16]| {
                    let t: Vector = x.iter().map(|&a| a as f64).collect();
                    let mut y = [0.; 6];
                    for k in 1..=76 {
                        let f = k as f64 * 50.;
                        let p = energy(&t, f);
                        for (v, w) in y.iter_mut().zip(mid_kernel(f)) {
                            *v += p * w;
                        }
                        if f >= 2400. {
                            y[4] += p;
                        }
                        y[5] += p;
                    }
                    y.map(f64::sqrt)
                };
                for (i, x) in frames.iter().enumerate().take(frames.len() - 1).skip(6) {
                    let a = features(x);
                    let b = features(&pcm[i * 160 + 40..i * 160 + 200]);
                    for j in 0..6 {
                        m[j].add(a[j], b[j]);
                    }
                }
                let r = m.map(|v| v.xy / (v.xx * v.yy).sqrt());
                assert!(r.iter().all(|v| v.is_finite()));
                eprintln!(
                    "speed {speed} mid {id} changed {changes} mid {:.4} low {:.4} upper {:.4} all {:.4}",
                    mean(&r[..2]),
                    mean(&r[2..4]),
                    r[4],
                    r[5]
                );
            }
        }
    }
    #[test]
    fn horizon_dynamic() {
        for speed in [1., 1.63] {
            let frames = dynamic_signal(speed);
            for id in 0..=4 {
                let mut h = horizon::Horizon::new(id).unwrap();
                let mut codes: Vec<_> = frames.iter().filter_map(|s| h.push(*s)).collect();
                codes.extend(h.finish());
                let mut rx = Receiver::combined(256, 0.).unwrap();
                let pcm: Vec<_> = codes.into_iter().flat_map(|v| rx.decode(Some(v))).collect();
                let mut m = [Moments::default(); 7];
                for (i, x) in frames.iter().enumerate().take(frames.len() - 1).skip(6) {
                    let a = reference(x);
                    let b = reference(&pcm[i * 160 + 40..i * 160 + 200]);
                    for j in 0..7 {
                        m[j].add(a[j], b[j]);
                    }
                }
                let r = m.map(|v| v.xy / (v.xx * v.yy).sqrt());
                assert!(r.iter().all(|v| v.is_finite()));
                eprintln!(
                    "speed {speed} horizon {id} low {:.4} mean {:.4}",
                    mean(&r[..3]),
                    mean(&r)
                );
            }
        }
    }
    fn benchmark(trace: bool, track: bool, speed: f64) {
        run_benchmark(trace, track, false, false, speed);
    }
    #[test]
    fn stable_dynamic() {
        for speed in [1., 1.63] {
            run_benchmark(true, false, true, false, speed);
        }
    }
    #[test]
    fn shape_dynamic() {
        for speed in [1., 1.63] {
            run_benchmark(true, false, false, true, speed);
        }
    }
    fn run_benchmark(trace: bool, track: bool, stable: bool, shape: bool, speed: f64) {
        let frames = dynamic_signal(speed);
        let mut baseline = vec![];
        for id in 0..=if stable || shape {
            5
        } else if track {
            8
        } else if trace {
            7
        } else {
            11
        } {
            let mut e = if shape {
                NextEncoder::shape(id)
            } else if stable {
                NextEncoder::stable(id)
            } else if track {
                NextEncoder::track(id)
            } else if trace {
                NextEncoder::trace(id)
            } else {
                NextEncoder::modulate(id)
            };
            let mut original = if stable || shape {
                NextEncoder::track(7)
            } else if track {
                NextEncoder::trace(6)
            } else {
                NextEncoder::modulate(5)
            };
            let mut rx = Receiver::combined(256, 0.).unwrap();
            let mut m = [Moments::default(); 7];
            let mut previous = [0; 160];
            let mut changed = 0;
            for (i, x) in frames.iter().enumerate() {
                let v = e.encode79(x, frames.get(i + 1), 0);
                if id == 0 {
                    baseline.push(v);
                    if trace {
                        assert_eq!(v, original.encode79(x, frames.get(i + 1), 0));
                    }
                }
                if v != baseline[i] {
                    changed += 1;
                }
                assert_eq!(
                    (v.pitch, v.voicing),
                    (baseline[i].pitch, baseline[i].voicing)
                );
                if let Some(state) = &e.encoder.modulation {
                    assert_eq!(
                        state.past.len(),
                        (i + 1).min(if track && (3..=5).contains(&id) {
                            19
                        } else if state.trace == 6 {
                            13
                        } else {
                            7
                        })
                    );
                    if stable {
                        let cap = match id {
                            0 => 0,
                            1..=3 => 13,
                            _ => 4,
                        };
                        assert_eq!(state.alternate.len(), (i + 1).min(cap));
                        if id == 4 {
                            assert_eq!(state.alternate.back(), state.past.back());
                        }
                    }
                    let h = &e.encoder.history;
                    let y = state.previous.unwrap();
                    for band in 0..13 {
                        let value = h
                            .log
                            .iter()
                            .enumerate()
                            .map(|(j, z)| {
                                kernel((j + 1) as f64 * h.hz, band) * (2. * (h.g + z)).exp2()
                                    / (2. * h.log.len() as f64)
                            })
                            .sum::<f64>();
                        assert!((value - y[band]).abs() < 1e-6 * value.max(1.));
                    }
                }
                let pcm = rx.decode(Some(v));
                if i > 6 {
                    let mut window = [0; 160];
                    window[..120].copy_from_slice(&previous[40..]);
                    window[120..].copy_from_slice(&pcm[..40]);
                    let a = reference(&frames[i - 1]);
                    let b = reference(&window);
                    for j in 0..7 {
                        m[j].add(a[j], b[j]);
                    }
                }
                previous = pcm;
            }
            let corr = m.map(|s| s.xy / (s.xx * s.yy).sqrt());
            assert!(corr.iter().all(|r| r.is_finite()));
            eprintln!(
                "id {id} changed {changed} low r {:.4} mean r {:.4}",
                mean(&corr[..3]),
                mean(&corr)
            );
        }
    }
}
