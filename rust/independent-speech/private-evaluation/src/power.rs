//! Direct short-term amplitude tracking on overlapping frequency bands.
use super::*;
use next::{Context, energy};

const N: usize = 15;
type Bands = [f64; N];
#[derive(Default, Clone)]
pub(super) struct Tracker {
    pub mask: u8,
    pub focus: u8,
    pub guard: u8,
    pub air: u8,
    pub cutoff: u8,
    previous: Option<Measure>,
    error: Bands,
    gain_error: f64,
    now: Measure,
    gain_target: f64,
    forecast: Measure,
}

#[derive(Default, Clone, Copy)]
struct Measure {
    bands: Bands,
    level: f64,
}
fn center_hz(i: usize) -> f64 {
    125. + 250. * i as f64
}

// Sparse rows of triangular filters. Clamping at the two outer centers
// includes low and high edge energy, and avoids an empty top band.
struct Grid(Vec<Vec<(usize, f64)>>);
impl Grid {
    fn new(hz: f64, n: usize, width: f64) -> Self {
        Self(
            (1..=n)
                .map(|i| {
                    let f = (i as f64 * hz).clamp(center_hz(0), center_hz(N - 1));
                    let mut row = Vec::with_capacity(4);
                    let mut sum = 0.;
                    for j in 0..N {
                        let w = 1. - (f - center_hz(j)).abs() / width;
                        if w > 0. {
                            row.push((j, w));
                            sum += w;
                        }
                    }
                    for (_, w) in &mut row {
                        *w /= sum;
                    }
                    row
                })
                .collect(),
        )
    }
    fn shape(&self, powers: impl Iterator<Item = f64>) -> Bands {
        let mut p = [0.; N];
        let mut sum = 0.;
        for (e, row) in powers.zip(&self.0) {
            sum += e;
            for &(j, w) in row {
                p[j] += w * e;
            }
        }
        p.map(|e| 0.5 * (e / sum.max(1e-20) + 1e-6).log2())
    }
}
fn measure(x: &[f64], grid: &Grid) -> Measure {
    tapered(x, grid, 2)
}
fn tapered(x: &[f64], grid: &Grid, tapers: usize) -> Measure {
    let dc = mean(x);
    let level = 0.5
        * (x.iter().map(|s| (s - dc).powi(2)).sum::<f64>() / 160.)
            .max(0.015625)
            .log2();
    // Two sine tapers pool complementary center and shoulder energy.
    let mut p = [0.; 80];
    for k in 1..=tapers {
        let k = k as f64;
        let y: [f64; 160] =
            std::array::from_fn(|i| (x[i] - dc) * (PI * k * (i as f64 + 1.) / 161.).sin());
        for (i, e) in p.iter_mut().enumerate() {
            *e += energy(&y, 50. * (i + 1) as f64);
        }
    }
    Measure {
        bands: grid.shape(p.into_iter()),
        level,
    }
}
fn trajectory(now: f64, old: f64, next: f64, error: f64) -> f64 {
    // A penalty on slope error pulls the desired level toward the
    // previous reconstruction error. Undo some interpolation smoothing
    // by adding a bounded temporal second difference to this target.
    now + 0.33 * error.clamp(-0.7, 0.7) + 0.20 * (now - 0.5 * (old + next)).clamp(-0.9, 0.9)
}

// Nearest few neighboring rows for each codebook, evaluated once locally.
pub(super) static NEAR: LazyLock<Vec<Vec<Vec<usize>>>> = LazyLock::new(|| {
    (0..6)
        .map(|g| {
            let b = bank(g);
            b.iter()
                .map(|row| {
                    let mut entries: Vec<_> = b
                        .iter()
                        .enumerate()
                        .map(|(i, r)| {
                            (
                                i,
                                r.iter().zip(row).map(|(x, y)| (x - y).powi(2)).sum::<f64>(),
                            )
                        })
                        .collect();
                    entries.sort_by(|a, b| a.1.total_cmp(&b.1));
                    entries.into_iter().take(15).map(|v| v.0).collect()
                })
                .collect()
        })
        .collect()
});

// Rank one-field proposals by the actual nonlinear objective. Retain
// their change in reconstructed residual, which adds exactly across
// disjoint fields. This permits paired moves even if both individual
// changes would be rejected by greedy coordinate descent.
fn joint(
    initial: Indices,
    current: &[f64],
    mut bound: f64,
    evaluate: impl Fn(&[f64]) -> (f64, Bands),
) -> Option<(Indices, Bands)> {
    let n = current.len();
    let bases = &experimental::BASES[n - 10];
    let mut trial = [0.; 56];
    let mut best = None;
    let mut proposals: Vec<Vec<(f64, usize, Vector)>> = Vec::new();
    for group in 0..6 {
        let start = [0, 3, 7, 11, 15, 19][group];
        let book = bank(group);
        let old = experimental::get(initial, group);
        let mut ranked: Vec<(f64, usize, Vector)> = vec![];
        for &row in &NEAR[group][old] {
            if row == old {
                continue;
            }
            trial[..n].copy_from_slice(current);
            for i in 0..book[old].len() {
                let d = book[row][i] - book[old][i];
                for (x, b) in trial[..n].iter_mut().zip(&bases[start + i]) {
                    *x += d * b;
                }
            }
            let (cost, out) = evaluate(&trial[..n]);
            if cost < bound {
                let mut v = initial;
                experimental::set(&mut v, group, row);
                bound = cost;
                best = Some((v, out));
            }
            let pos = ranked.partition_point(|r| r.0 <= cost);
            if pos < 4 {
                let delta = trial[..n].iter().zip(current).map(|(a, b)| a - b).collect();
                ranked.insert(pos, (cost, row, delta));
                ranked.truncate(4);
            }
        }
        for (g, other) in proposals.iter().enumerate() {
            for (_, i, a) in other {
                for (_, j, b) in &ranked {
                    for k in 0..n {
                        trial[k] = current[k] + a[k] + b[k];
                    }
                    let (cost, out) = evaluate(&trial[..n]);
                    if cost < bound {
                        let mut v = initial;
                        experimental::set(&mut v, g, *i);
                        experimental::set(&mut v, group, *j);
                        bound = cost;
                        best = Some((v, out));
                    }
                }
            }
        }
        proposals.push(ranked);
    }
    best
}

// Only dispatch on the current frame. Neither an old voiced decision nor
// an uncommitted competing codeword changes the gate.
fn eligible(id: u8, code: u8, hz: f64, mags: &[f64]) -> bool {
    if id == 0 || code == 16 {
        return true;
    }
    let count = (PROFILE[0][code as usize] as u8).count_ones();
    match id {
        1 => count <= 1,
        2 => count <= 2,
        3 => {
            let mut voiced_power = 0.;
            let mut total = 0.;
            for (i, m) in mags.iter().enumerate() {
                total += m * m;
                if voiced(code as usize, (i + 1) as f64 * hz) {
                    voiced_power += m * m;
                }
            }
            voiced_power <= 0.30 * total
        }
        4..=6 => count < 8,
        _ => false,
    }
}

// Optional extension of air 2. Preserve the original two-band eligibility
// even if a single low frequency partial dominates the frame power.
fn within_cutoff(id: u8, code: u8, hz: f64, mags: &[f64]) -> bool {
    let count = (PROFILE[0][code as usize] as u8).count_ones();
    match id {
        1..=6 => count <= u32::from(id),
        7 | 8 => count <= 2,
        9 | 10 => count <= 4,
        11 | 12 if count <= 6 => {
            if count <= 2 {
                return true;
            }
            let limit = if id == 11 { 0.45 } else { 0.70 };
            let mut periodic = 0.;
            let mut total = 0.;
            for (i, &m) in mags.iter().enumerate() {
                total += m * m;
                if voiced(code as usize, hz * (i + 1) as f64) {
                    periodic += m * m;
                }
            }
            total > 0. && periodic <= limit * total
        }
        _ => false,
    }
}
impl Tracker {
    pub fn search(
        &mut self,
        v: &mut Indices,
        residual: &[f64],
        mags: &[f64],
        h: &History,
        ctx: &Context,
    ) {
        let (hz, n) = shape(v.pitch);
        if self.cutoff != 0 && !within_cutoff(self.cutoff, v.voicing, hz, mags) {
            return;
        }
        let scoring = match self.cutoff {
            7 | 9 => 10,
            8 | 10 => 7,
            _ => self.air,
        };
        if !eligible(self.air, v.voicing, hz, mags) {
            return;
        }
        let mixed = self.air != 0 && v.voicing != 16;
        let width = 355f64.max(hz * 1.25);
        let pcm_grid = Grid::new(50., 80, width);
        self.now = match self.air {
            9 => tapered(&ctx.x[160..320], &pcm_grid, 4),
            _ => measure(&ctx.x[160..320], &pcm_grid),
        };
        if self.mask & 16 != 0 {
            self.forecast = measure(&ctx.x[320..], &pcm_grid);
        }
        let mut target = self.now.bands;
        self.gain_target = self.now.level;
        if self.mask & 4 != 0
            && let Some(previous) = self.previous
        {
            let next = measure(&ctx.x[320..], &pcm_grid);
            if self.now.level > 4. && previous.level > 4. && next.level > 4. {
                self.gain_target =
                    trajectory(self.now.level, previous.level, next.level, self.gain_error);
                for (j, z) in target.iter_mut().enumerate() {
                    *z = trajectory(*z, previous.bands[j], next.bands[j], self.error[j]);
                }
            }
        }
        if self.mask & 2 == 0 || self.now.level < 2. {
            return;
        }
        let grid = Grid::new(hz, n, width);
        let pred = h.prediction_mode(hz, n, 0);
        let peak = mags.iter().copied().fold(0., f64::max);
        let weights: Vector = mags.iter().map(|x| 0.2 + (x / peak).sqrt()).collect();
        let norm = weights.iter().sum::<f64>();
        let mut importance = [1.; N];
        for (j, t) in target.iter_mut().enumerate() {
            let f = center_hz(j);
            importance[j] = 0.4 + 0.60 * (*t * 0.42).exp2();
            if self.mask & 8 != 0 {
                importance[j] *= 1. + 1.3 * (-((f - 2350.) / 630.).powi(2)).exp();
                *t -= 0.17 * ((f - 1250.) / 1650.).clamp(0., 1.);
            }
        }
        if self.focus & 4 != 0
            && let Some(previous) = self.previous
            && previous.level > 3.
            && self.now.level > 3.
        {
            for j in 0..N {
                // Directly prioritize bands changing relative to overall
                // frame level, adding a small slope error penalty only
                // where successive relative levels remain comparable.
                let change = (target[j] - previous.bands[j]).abs();
                importance[j] *= 1. + 0.90 * change.min(1.4);
                target[j] += 0.18 * self.error[j].clamp(-0.65, 0.65) / (1. + change * change);
            }
        }
        let fine = (self.focus & 2 != 0 || scoring == 10).then(|| {
            let width = 240f64.max(1.1 * hz);
            (
                Grid::new(hz, n, width),
                measure(&ctx.x[160..320], &Grid::new(50., 80, width)).bands,
            )
        });
        let mass = importance.iter().sum::<f64>();
        let evaluate = |r: &[f64]| {
            let actual = grid.shape(r.iter().zip(&pred).map(|(a, b)| (2. * (a + b)).exp2()));
            let line = weights
                .iter()
                .enumerate()
                .map(|(i, w)| w * (r[i] - residual[i]).powi(2))
                .sum::<f64>()
                / norm;
            let band = (0..N)
                .map(|j| importance[j] * (actual[j] - target[j]).powi(2))
                .sum::<f64>()
                / mass;
            let band = if let Some((narrow, goal)) = &fine {
                let out = narrow.shape(r.iter().zip(&pred).map(|(a, b)| (2. * (a + b)).exp2()));
                let fine_loss = (0..N)
                    .map(|j| importance[j] * (out[j] - goal[j]).powi(2))
                    .sum::<f64>()
                    / mass;
                0.55 * band + 0.45 * fine_loss
            } else {
                band
            };
            let value = match scoring {
                7 => 0.14 * line + 0.86 * band,
                8 => 0.48 * line + 0.52 * band,
                _ => 0.32 * line + 0.68 * band,
            };
            (value, actual)
        };
        let initial = *v;
        if (self.guard == 5 && initial.voicing == 16) || (self.guard == 6 && initial.voicing != 16)
        {
            return;
        }
        let mut current = expand(*v, n);
        let (mut cost, mut output) = evaluate(&current);
        let mut trial = [0.; 56];
        let bases = &experimental::BASES[n - 10];
        for group in [0, 1, 2, 3, 4, 5, 0, 1] {
            if self.air == 6 && mixed && group < 2 {
                continue;
            }
            let start = [0, 3, 7, 11, 15, 19][group];
            let book = bank(group);
            let old = experimental::get(*v, group);
            for &candidate in &NEAR[group][old] {
                if candidate == old {
                    continue;
                }
                trial[..n].copy_from_slice(&current);
                for i in 0..book[old].len() {
                    let delta = book[candidate][i] - book[old][i];
                    for (x, b) in trial[..n].iter_mut().zip(&bases[start + i]) {
                        *x += delta * b;
                    }
                }
                let (score, actual) = evaluate(&trial[..n]);
                if score < cost {
                    cost = score;
                    output = actual;
                    experimental::set(v, group, candidate);
                }
            }
            if experimental::get(*v, group) != old {
                current = expand(*v, n);
            }
        }
        if self.focus & 1 != 0
            && let Some((chosen, actual)) = joint(*v, &current, cost, evaluate)
        {
            *v = chosen;
            output = actual;
        }
        let guard_mode = if mixed && self.air == 4 {
            8
        } else if mixed && self.air == 5 {
            9
        } else {
            self.guard
        };
        if matches!(guard_mode, 2..=4 | 7..=9) && *v != initial {
            let guard = Guard {
                mode: guard_mode,
                original: initial,
                weights: &weights,
                pred: &pred,
                mags,
                residual,
            };
            (*v, output) = guard.pick(*v, evaluate);
        }
        self.error = std::array::from_fn(|j| output[j] - self.now.bands[j]);
    }
    pub fn finish(&mut self, v: &mut Indices, shape_rms: f64, prior: f64) {
        let offset = shape_rms.log2() + 0.5 * prior;
        if self.mask & 16 != 0 {
            // Optimize two successive differential gain entries and commit
            // just the first. The log-shape spread is the negative mean of
            // relative log amplitudes by the arithmetic/geometric mean identity.
            let drift = (mean(&self.now.bands) - mean(&self.forecast.bands)).clamp(-0.6, 0.6);
            let next_bias = shape_rms.log2() + drift;
            let valid = self.forecast.level > 3. && self.now.level > 3.;
            let loss = |e: f64| ((0.75 * e).exp2() - 1.).powi(2) + 0.12 * e * e;
            let goal = self.now.level;
            v.gain = best(32, |i| {
                let g = 0.5 * prior + PROFILE[1][i];
                let error = g + shape_rms.log2() - goal;
                let here = loss(error);
                if !valid {
                    return here;
                }
                let desired = self.forecast.level - next_bias - 0.5 * g;
                let future = PROFILE[1]
                    .iter()
                    .map(|index| loss(index - desired))
                    .fold(f64::INFINITY, f64::min);
                here + 0.72 * future.min(1.0)
            }) as u8;
        } else if self.mask & 1 != 0 {
            let goal = self.gain_target - offset;
            v.gain = best(32, |i| (PROFILE[1][i] - goal).abs()) as u8;
        }
        self.gain_error = offset + PROFILE[1][v.gain as usize] - self.now.level;
        self.previous = Some(self.now);
    }
}

// A secondary search over the Cartesian product of two field selections,
// using one shared reconstruction history. Only the winning history advances.
struct Guard<'a> {
    mode: u8,
    original: Indices,
    weights: &'a [f64],
    pred: &'a [f64],
    mags: &'a [f64],
    residual: &'a [f64],
}
#[derive(Clone, Copy)]
struct Error {
    raw: f64,
    line: f64,
    noise: f64,
    shape: f64,
}
impl Guard<'_> {
    fn metrics(&self, r: &[f64]) -> Error {
        let hz = shape(self.original.pitch).0;
        let norm = self.weights.iter().sum::<f64>();
        let mut log: Vector = self.mags.iter().map(|m| m.log2()).collect();
        center(&mut log);
        let mut result = Error {
            raw: 0.,
            line: 0.,
            noise: 0.,
            shape: 0.,
        };
        for (i, &res) in r.iter().enumerate() {
            let actual = res + self.pred[i];
            let loss = self.weights[i] * (actual - log[i]).powi(2) / norm;
            result.raw += loss;
            result.line += self.weights[i] * (res - self.residual[i]).powi(2) / norm;
            if !voiced(self.original.voicing as usize, (i + 1) as f64 * hz) {
                result.noise += loss;
            }
            result.shape += (2. * actual).exp2();
        }
        result.shape = 0.5 * result.shape.log2();
        result
    }
    fn acceptable(&self, a: Error, b: Error) -> bool {
        match self.mode {
            2 => b.raw <= a.raw,
            3 => b.line <= 1.05 * a.line,
            4 => b.noise <= a.noise && b.raw <= 1.08 * a.raw,
            8 => b.raw - b.noise <= a.raw - a.noise,
            9 => b.raw - b.noise <= 1.05 * (a.raw - a.noise) && b.noise <= a.noise,
            _ => true,
        }
    }
    fn pick(&self, proposal: Indices, score: impl Fn(&[f64]) -> (f64, Bands)) -> (Indices, Bands) {
        let fields: Vec<usize> = (0..6)
            .filter(|&g| experimental::get(self.original, g) != experimental::get(proposal, g))
            .collect();
        let n = self.pred.len();
        let x = expand(self.original, n);
        let start = self.metrics(&x);
        let (base, bands) = score(&x);
        let mut best = (self.original, bands);
        let mut cost = base;
        for mask in 1..1usize << fields.len() {
            let mut trial = self.original;
            for (k, &g) in fields.iter().enumerate() {
                if mask & (1 << k) != 0 {
                    experimental::set(&mut trial, g, experimental::get(proposal, g));
                }
            }
            let r = expand(trial, n);
            let (mut value, bands) = score(&r);
            if value >= cost {
                continue;
            }
            let now = self.metrics(&r);
            if !self.acceptable(start, now) {
                continue;
            }
            if self.mode == 7 {
                // Limit excess line distortion, unvoiced error and shifts
                // in geometric-to-RMS gain, without changing gain selection.
                value += 0.40 * (now.line - start.line).max(0.)
                    + 0.24 * (now.noise - start.noise).max(0.)
                    + 0.18 * (now.shape - start.shape).powi(2);
            }
            if value < cost {
                cost = value;
                best = (trial, bands);
            }
        }
        best
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;

    fn correlation(a: &[f64], b: &[f64]) -> f64 {
        let (aa, bb) = (mean(a), mean(b));
        let mut sum = [0.; 3];
        for (&x, &y) in a.iter().zip(b) {
            let (x, y) = (x - aa, y - bb);
            sum[0] += x * x;
            sum[1] += y * y;
            sum[2] += x * y;
        }
        sum[2] / (sum[0] * sum[1]).sqrt()
    }

    #[test]
    fn amplitude_modulation() {
        modulation(false, false);
    }
    #[test]
    fn focus_modulation() {
        modulation(true, false);
    }
    #[test]
    fn guard_modulation() {
        modulation(true, true);
    }
    fn modulation(focus: bool, guard: bool) {
        // Input harmonics on a 100 Hz grid. Known independent per-band
        // modulation. Evaluate with non-overlapping 500 Hz intervals.
        let frames: Vec<Samples> = (0..88)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let level = 1200. * (1. + 0.57 * (11. * t).cos());
                    let x = (1..=36)
                        .map(|k| {
                            let f = k as f64 * 100.;
                            let b = (f / 500.).floor();
                            let env = 1. + 0.75 * ((16. + b * 4.2) * t - 0.6 * b).sin();
                            let wave = (2. * PI * f * t + 0.31 * (k * k) as f64).sin();
                            level * env * wave / (1. + 0.25 * b)
                        })
                        .sum::<f64>();
                    x as i16
                })
            })
            .collect();
        let mut expected: [Vector; 8] = Default::default();
        for frame in &frames {
            let x = frame.map(f64::from);
            let mut p = [0.; 8];
            for j in 1..80 {
                p[j / 10] += energy(&x, j as f64 * 50.);
            }
            for (b, y) in p.into_iter().enumerate() {
                expected[b].push(y.sqrt());
            }
        }
        let mut nominal = vec![];
        let mut levels = [0.; 32];
        let mut correlations = [[0.; 2]; 32];
        let cases: &[u8] = if focus {
            &[0, 1, 2, 3, 4, 5, 6, 7]
        } else {
            &[0, 1, 2, 3, 5, 6, 7, 10, 11, 14, 15, 16, 18, 22, 26, 30]
        };
        for &id in cases {
            let mut encoder = if guard {
                NextEncoder::guard(id)
            } else if focus {
                NextEncoder::focus(id)
            } else {
                NextEncoder::power(id)
            };
            let mut history = History::default();
            let mut obtained: [Vector; 8] = Default::default();
            let mut err = 0.;
            for (j, frame) in frames.iter().enumerate() {
                let v = encoder.encode79(frame, frames.get(j + 1), 0);
                if id == 0 {
                    nominal.push(v);
                }
                assert_eq!((v.pitch, v.voicing), (nominal[j].pitch, nominal[j].voicing));
                if !focus && (id == 1 || id == 5) {
                    assert_eq!(
                        Indices {
                            gain: nominal[j].gain,
                            ..v
                        },
                        nominal[j]
                    );
                }
                history.update(v);
                let mut p = [0.; 8];
                for (i, z) in history.log.iter().enumerate() {
                    let b = ((history.hz * (i + 1) as f64 / 500.).floor() as usize).min(7);
                    p[b] += (2. * (z + history.g)).exp2() / (2. * history.log.len() as f64);
                }
                for (b, y) in p.into_iter().enumerate() {
                    obtained[b].push(y.sqrt());
                }
                let actual = frame.iter().map(|&s| f64::from(s).powi(2)).sum::<f64>() / 160.;
                if j > 2 {
                    err += (10. * (p.iter().sum::<f64>() / actual).log10()).powi(2);
                }
            }
            let corr: Vector = (0..8)
                .map(|j| correlation(&expected[j][3..], &obtained[j][3..]))
                .collect();
            correlations[id as usize] = [mean(&corr), corr[4]];
            levels[id as usize] = (err / 85.).sqrt();
            eprintln!(
                "mask {id:02} level {:.3} dB mean r {:.4} r(2-2.5k) {:.4}",
                levels[id as usize],
                mean(&corr),
                corr[4]
            );
            assert!(corr.iter().all(|x| x.is_finite()));
        }
        if focus {
            return;
        }
        assert!(levels[1] < levels[0]);
        assert!(levels[30] < levels[0]);
        assert!(correlations[18][0] > correlations[0][0]);
        assert!(correlations[6][1] > correlations[0][1]);
    }
    #[test]
    fn joint_moves() {
        let initial = Indices {
            pitch: 80,
            voicing: 8,
            gain: 11,
            prba13: 77,
            prba47: 54,
            hoc: [4, 1, 3, 2],
        };
        let (_, n) = shape(initial.pitch);
        let current = expand(initial, n);
        let mut paired = 0;
        for a in 0..6 {
            for b in a + 1..6 {
                let mut goal = initial;
                for g in [a, b] {
                    let j = NEAR[g][experimental::get(initial, g)][1];
                    experimental::set(&mut goal, g, j);
                }
                let measured = expand(goal, n);
                let score = |x: &[f64]| {
                    (
                        x.iter()
                            .zip(&measured)
                            .map(|(a, b)| (a - b).powi(2))
                            .sum::<f64>(),
                        [0.; N],
                    )
                };
                let before = score(&current).0;
                if let Some((v, _)) = joint(initial, &current, before, score) {
                    let actual = score(&expand(v, n)).0;
                    assert!(actual < before + 1e-10);
                    assert_eq!(
                        (v.pitch, v.voicing, v.gain),
                        (initial.pitch, initial.voicing, initial.gain)
                    );
                    if v == goal {
                        paired += 1;
                    }
                }
            }
        }
        assert!(paired > 0);
    }
    #[test]
    fn guard_limits() {
        let a = Indices {
            pitch: 75,
            voicing: 8,
            gain: 7,
            prba13: 110,
            prba47: 37,
            hoc: [8, 4, 7, 1],
        };
        let b = Indices {
            prba13: 111,
            prba47: 8,
            hoc: [12, 5, 10, 4],
            ..a
        };
        let (_, n) = shape(a.pitch);
        let old = expand(a, n);
        let new = expand(b, n);
        let target: Vector = old
            .iter()
            .zip(&new)
            .map(|(x, y)| 0.65 * x + 0.35 * y)
            .collect();
        let weights = vec![1.; n];
        let pred = vec![0.; n];
        let mags: Vector = target.iter().map(|m| m.exp2()).collect();
        let score = |r: &[f64]| {
            (
                r.iter()
                    .zip(&new)
                    .map(|(x, y)| (x - y).powi(2))
                    .sum::<f64>(),
                [0.; N],
            )
        };
        for mode in [2, 3, 4, 7, 8, 9] {
            let guard = Guard {
                mode,
                original: a,
                weights: &weights,
                pred: &pred,
                mags: &mags,
                residual: &target,
            };
            let (v, _) = guard.pick(b, score);
            let out = expand(v, n);
            let before = guard.metrics(&old);
            let after = guard.metrics(&out);
            assert!(score(&out).0 <= score(&old).0);
            match mode {
                2 => assert!(after.raw <= before.raw),
                3 => assert!(after.line <= 1.05 * before.line),
                4 => assert!(after.noise <= before.noise && after.raw <= 1.08 * before.raw),
                8 => assert!(after.raw - after.noise <= before.raw - before.noise),
                9 => assert!(
                    after.raw - after.noise <= 1.05 * (before.raw - before.noise)
                        && after.noise <= before.noise
                ),
                _ => {}
            }
            for g in 0..6 {
                let t = experimental::get(v, g);
                assert!(t == experimental::get(a, g) || t == experimental::get(b, g));
            }
        }
    }
    #[test]
    fn energy_partition() {
        for i in 0..120 {
            let (hz, n) = shape(i);
            let grid = Grid::new(hz, n, 355f64.max(hz * 1.25));
            let e = grid.shape((1..=n).map(|k| 1. / k as f64));
            let total = e.iter().map(|z| (2. * z).exp2() - 1e-6).sum::<f64>();
            assert!((total - 1.).abs() < 1e-9);
        }
    }
}

#[cfg(test)]
mod air_tests {
    use super::*;
    use crate::next::NextEncoder;
    #[test]
    fn gates() {
        let mut low = [1.; 36];
        low[..4].fill(10.);
        let mut high = [1.; 36];
        high[4..].fill(10.);
        for id in 1..=10 {
            assert!(eligible(id, 16, 100., &low));
            assert!(!eligible(id, 0, 100., &high));
        }
        assert!(!eligible(3, 14, 100., &low));
        assert!(eligible(3, 14, 100., &high));
        assert!(eligible(1, 14, 100., &low));
        assert!(!eligible(1, 12, 100., &low));
        assert!(eligible(2, 12, 100., &low));
        assert!(!eligible(2, 10, 100., &low));
    }
    #[test]
    fn cutoff_gates() {
        for pitch in 0..120 {
            let (hz, n) = shape(pitch);
            let mags = vec![1.; n];
            for code in 0..32 {
                let count = (PROFILE[0][code as usize] as u8).count_ones();
                for id in 1..=12 {
                    let selected = within_cutoff(id, code, hz, &mags);
                    if count >= 7 {
                        assert!(!selected);
                    }
                    match id {
                        1..=6 => assert_eq!(selected, count <= u32::from(id)),
                        7 | 8 => assert_eq!(selected, count <= 2),
                        9 | 10 => assert_eq!(selected, count <= 4),
                        _ if count <= 2 => assert!(selected),
                        _ => {}
                    }
                }
            }
        }
        // A three-band low-pass mask covers 14 harmonics at 100 Hz.
        let mut mags = [1.; 36];
        assert!(within_cutoff(11, 10, 100., &mags));
        mags[..14].fill(1.5);
        assert!(!within_cutoff(11, 10, 100., &mags));
        assert!(within_cutoff(12, 10, 100., &mags));
        mags[..14].fill(5.);
        assert!(!within_cutoff(12, 10, 100., &mags));
        assert!(within_cutoff(11, 12, 100., &mags));
    }
    #[test]
    fn cutoff_strong_voicing() {
        let mut control = NextEncoder::predict(20);
        let mut all: Vec<_> = (1..=12).map(NextEncoder::cutoff).collect();
        let harmonic: Samples = std::array::from_fn(|i| {
            (1..=30)
                .map(|k| {
                    800. * (2. * PI * 125. * i as f64 * k as f64 / 8000. + 0.21 * (k * k) as f64)
                        .sin()
                })
                .sum::<f64>() as i16
        });
        let mut strong = 0;
        for _ in 0..6 {
            let base = control.encode79(&harmonic, Some(&harmonic), 0);
            if (PROFILE[0][base.voicing as usize] as u8).count_ones() >= 7 {
                strong += 1;
                for enc in &mut all {
                    assert_eq!(enc.encode79(&harmonic, Some(&harmonic), 0), base);
                }
            } else {
                panic!("strong-voicing stimulus failed");
            }
        }
        assert_eq!(strong, 6);
    }
    fn sample() -> Vec<Samples> {
        let mut seed = 113u32;
        let (mut u, mut v) = (0., 0.);
        (0..120)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed as i32 >> 20) as f64;
                    let f = 2180. + 570. * (12.7 * t).sin();
                    let p = noise + 1.76 * (2. * PI * f / 8000.).cos() * u - 0.81 * v;
                    (u, v) = (p, u);
                    let phase = 2. * PI * (131. * t + 4. * t * t);
                    let voiced = 3500.
                        * (phase.sin() + 0.8 * (phase * 2.).sin() + 0.25 * (phase * 3.).sin());
                    (match j % 30 {
                        0..=9 => p + noise * 0.4,
                        10..=19 => p + voiced,
                        _ => (1..=30)
                            .map(|k| {
                                850. * (2. * PI * 125. * t * k as f64 + 0.25 * (k * k) as f64).sin()
                            })
                            .sum::<f64>(),
                    }) as i16
                })
            })
            .collect()
    }
    #[test]
    fn mixed_resonances() {
        score_stream(false, false)
    }
    #[test]
    fn cutoff_resonances() {
        score_stream(true, false)
    }
    #[test]
    fn cutoff_broad() {
        score_stream(true, true);
    }
    fn score_stream(cutoff: bool, broad: bool) {
        let mut seed = 394u32;
        let frames = if !broad {
            sample()
        } else {
            (0..108)
                .map(|j| {
                    std::array::from_fn(|i| {
                        let count = j / 12;
                        let t = (i + 160 * j) as f64 / 8000.;
                        seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                        let noise = (seed as i32 >> 20) as f64;
                        let harmonics = (1..=30)
                            .filter(|&k| 125 * k < 500 * count)
                            .map(|k| {
                                let amplitude =
                                    920. + 380. * (t * 13. + 0.035 * (k * k) as f64).sin();
                                amplitude
                                    * (2. * PI * 125. * k as f64 * t + 0.27 * (k * k) as f64).sin()
                            })
                            .sum::<f64>();
                        (noise + harmonics) as i16
                    })
                })
                .collect()
        };
        let mut controls = if cutoff {
            NextEncoder::air(2)
        } else {
            NextEncoder::guard(6)
        };
        let mut candidates: Vec<_> = if cutoff {
            (0..=12).map(NextEncoder::cutoff).collect()
        } else {
            (0..=10).map(NextEncoder::air).collect()
        };
        let mut histories: Vec<History> = vec![History::default(); candidates.len()];
        let mut count = [0; 3];
        let mut loss = vec![[0.; 3]; candidates.len()];
        let mut histogram = [0; 9];
        for (j, x) in frames.iter().enumerate() {
            let next = frames.get(j + 1);
            let base = controls.encode79(x, next, 0);
            histogram[(PROFILE[0][base.voicing as usize] as u8).count_ones() as usize] += 1;
            let class = match base.voicing {
                16 => 0,
                0 => 2,
                _ => 1,
            };
            count[class] += 1;
            let samples = x.map(f64::from);
            let mut reference = [0.; 7];
            for k in 1..=70 {
                reference[(k - 1) / 10] += energy(&samples, 50. * k as f64);
            }
            let ref_total = reference.iter().sum::<f64>();
            for (i, e) in candidates.iter_mut().enumerate() {
                let v = e.encode79(x, next, 0);
                if i == if cutoff { 2 } else { 0 } {
                    assert_eq!(v, base);
                }
                assert_eq!((v.pitch, v.voicing), (base.pitch, base.voicing));
                let h = &mut histories[i];
                h.update(v);
                let mut got = [0.; 7];
                for (k, z) in h.log.iter().enumerate() {
                    let b = (((k + 1) as f64 * h.hz / 500.).ceil() as usize).saturating_sub(1);
                    if b < 7 {
                        got[b] += (2. * z).exp2();
                    }
                }
                let total = got.iter().sum::<f64>();
                loss[i][class] += got
                    .iter()
                    .zip(reference)
                    .map(|(a, b)| {
                        let err = 10. * ((a / total + 0.0001) / (b / ref_total + 0.0001)).log10();
                        err * err
                    })
                    .sum::<f64>()
                    / 7.;
            }
        }
        eprintln!("unvoiced/mixed/voiced counts {count:?}, voiced bands {histogram:?}");
        assert!(count.iter().all(|&n| n > 0));
        if broad {
            assert!(histogram[2..=6].iter().all(|&n| n > 0));
        }
        for (i, row) in loss.iter().enumerate() {
            let score: [f64; 3] = std::array::from_fn(|j| (row[j] / count[j] as f64).sqrt());
            assert!(score.iter().all(|v| v.is_finite()));
            eprintln!(
                "{} {i}: {score:.3?} dB",
                if cutoff { "cutoff" } else { "air" }
            );
        }
    }
}
