//! Private D-STAR acoustic experiment derived from measured synthetic I/O.
pub(crate) mod spectrum;
use super::*;
use independent_speech::dstar;
pub(super) static RESPONSE: LazyLock<Vec<Vector>> = LazyLock::new(measured::star);
pub(super) const OFF: [usize; 7] = [0, 512, 640, 656, 672, 688, 696];
// Each codeword must be evaluated only once. Match Iterator::min_by
// using a strict comparison so tied costs still keep the earliest index.
fn minimize(n: usize, score: impl Fn(usize) -> f64) -> usize {
    let mut winner = 0;
    let mut cost = score(0);
    for i in 1..n {
        let trial = score(i);
        if trial.total_cmp(&cost).is_lt() {
            winner = i;
            cost = trial;
        }
    }
    winner
}
fn select(j: usize, x: &[f64]) -> usize {
    minimize(OFF[j + 1] - OFF[j], |i| {
        RESPONSE[OFF[j] + i]
            .iter()
            .zip(x)
            .map(|(a, b)| (a - b).powi(2))
            .sum()
    })
}
fn fit(x: &[f64]) -> ([usize; 6], Vector) {
    let sizes = blocks(x.len());
    let mut ids = [0; 6];
    let mut start = 0;
    let mut a = [0.; 8];
    for (j, m) in sizes.into_iter().enumerate() {
        let c = dct(&x[start..start + m]);
        a[2 * j] = c[0] + SQRT_2 * c[1];
        a[2 * j + 1] = c[0] - SQRT_2 * c[1];
        ids[2 + j] = select(2 + j, &c[2..]);
        start += m;
    }
    let mut r = dct(&a);
    ids[0] = select(0, &r[1..4]);
    ids[1] = select(1, &r[4..]);
    r[0] = 0.;
    r[1..4].copy_from_slice(&RESPONSE[ids[0]]);
    r[4..].copy_from_slice(&RESPONSE[512 + ids[1]]);
    let b = inverse(&r);
    let mut out = vec![];
    for (j, m) in sizes.into_iter().enumerate() {
        let mut c = vec![0.; m];
        c[0] = (b[2 * j] + b[2 * j + 1]) * 0.5;
        c[1] = (b[2 * j] - b[2 * j + 1]) / (2. * SQRT_2);
        for (v, &t) in c[2..].iter_mut().zip(&RESPONSE[OFF[j + 2] + ids[j + 2]]) {
            *v = t
        }
        out.extend(inverse(&c));
    }
    center(&mut out);
    (ids, out)
}
fn wire(p: usize, g: usize, v: usize, ids: [usize; 6]) -> [u8; 9] {
    let [a, b, c, d, e, f] = ids;
    let values = [
        (p >> 1, 6),
        (g >> 2, 4),
        (a >> 2, 7),
        (b >> 2, 5),
        (c, 4),
        (d, 4),
        (e, 4),
        (f, 3),
        (v, 4),
        (g & 3, 2),
        (a & 3, 2),
        (b & 3, 2),
        (p & 1, 1),
    ];
    let mut bits = [0; 48];
    let mut pos = 0;
    for (x, n) in values {
        assert!(x < 1 << n);
        for i in (0..n).rev() {
            bits[pos] = ((x >> i) & 1) as u8;
            pos += 1;
        }
    }
    dstar::encode(&bits).unwrap()
}
#[derive(Default)]
pub struct Tx {
    prev: Vector,
}
impl Tx {
    pub fn encode(&mut self, x: &Samples, v: Indices) -> [u8; 9] {
        let mut mask = 0;
        for i in 0..4 {
            mask = mask * 2 + voiced(v.voicing as usize, i as f64 * 1000. + 350.) as usize;
        }
        self.analyze(x, pitch_center(v.pitch).unwrap(), mask, None)
    }
    fn analyze(
        &mut self,
        x: &Samples,
        f: f64,
        mask: usize,
        ctx: Option<&next::Context>,
    ) -> [u8; 9] {
        let p = ((417.89 / f).ln() / 0.015086).round().clamp(0., 122.) as usize;
        let hz = 417.89 * (-0.015086 * p as f64).exp();
        let n = ((3701.6 / hz).floor() as usize).clamp(10, 56);
        let mut window = [0.; 160];
        for (i, y) in window.iter_mut().enumerate() {
            *y = (1. - (PI * i as f64 / 80.).cos()) * x[i] as f64
        }
        let rms = (x.iter().map(|&a| (a as f64).powi(2)).sum::<f64>() / 160.).sqrt();
        let values = spectrum::harmonics(&window, hz, n);
        let mut target: Vector = values[..n * 3]
            .chunks_exact(3)
            .map(|v| {
                let sum = v[0] + v[1] + v[2];
                (sum.sqrt() / 160. + rms * 0.0005 + 0.2).log2()
            })
            .collect();
        // Blend the wider analysis window more conservatively when gliding
        // between periods. Keep more contrast in the current frame.
        if let Some(ctx) = ctx {
            let mix = if cfg!(feature = "dstar-657") {
                0.45
            } else if cfg!(feature = "dstar-656") {
                0.65
            } else {
                0.5
            };
            let mut mags: Vector = target.iter().map(|a| a.exp2()).collect();
            ctx.improve_mags_impl::<true>(hz, &mut mags);
            for (t, m) in target.iter_mut().zip(mags) {
                *t += mix * (m.max(0.1).log2() - *t);
            }
        }
        center(&mut target);
        for t in &mut target {
            *t *= if cfg!(feature = "dstar-657") {
                0.995
            } else if cfg!(feature = "dstar-656") {
                0.98
            } else {
                0.95
            };
        }
        let mut pred = vec![0.; n];
        if !self.prev.is_empty() {
            for (i, y) in pred.iter_mut().enumerate() {
                let j = (((i + 1) * self.prev.len()) as f64 / n as f64 - 1.).max(0.);
                *y = 0.8
                    * (self.prev[j as usize] * (1. - j.fract())
                        + self.prev[j.ceil() as usize] * j.fract());
            }
            center(&mut pred);
        }
        for (t, a) in target.iter_mut().zip(&pred) {
            *t -= a;
        }
        let (mut ids, mut recon) = fit(&target);
        refine(&mut ids, &mut recon, &target, &pred, hz);
        for (a, t) in recon.iter_mut().zip(&pred) {
            *a += *t;
        }
        let scale = (recon.iter().map(|t| (2. * t).exp2()).sum::<f64>() / (2. * n as f64)).sqrt();
        // Soften the frame boundaries in the gain estimate. The window
        // moves 1.5 ms into stored history without buffering more speech.
        let (level, slope) = if cfg!(feature = "dstar-656")
            && let Some(c) = ctx
        {
            static WEIGHTS: LazyLock<[f64; 160]> = LazyLock::new(|| {
                std::array::from_fn(|i| 1. - 0.8 * (PI * (i as f64 + 0.5) / 80.).cos())
            });
            let sum = c.x[148..308]
                .iter()
                .zip(WEIGHTS.iter())
                .map(|(x, w)| x * x * w)
                .sum::<f64>();
            (
                (sum / 160.).sqrt(),
                if cfg!(feature = "dstar-657") {
                    0.22
                } else {
                    0.16
                },
            )
        } else {
            (rms, 0.1)
        };
        let mut desired = (level.max(1.) / scale).log2() + slope * (scale.log2() - 1.);
        // Compare captured band energies with the harmonic approximation.
        // Blend the average mismatch into the achievable gain.
        if let Some(c) = ctx {
            let (b, m) = modulation::measure_impl::<true>(&c.x[160..320], true);
            let centers = [
                175., 325., 475., 650., 840., 1050., 1275., 1500., 1820., 2190., 2620., 3110.,
                3570., 756., 952., 190., 270.,
            ];
            let powers: Vector = recon.iter().map(|&t| (2. * (t + desired)).exp2()).collect();
            let mut err = 0.;
            for (j, &f) in centers.iter().enumerate() {
                let width = if j < 13 {
                    255. + 0.088 * f
                } else {
                    125. + 0.085 * f
                };
                let total = if j < 13 { b[j] } else { m[j - 13] };
                let kernel = |i: usize| (1. - ((i + 1) as f64 * hz - f).abs() / width).max(0.);
                let energy = powers
                    .iter()
                    .enumerate()
                    .map(|(i, &t)| kernel(i) * t)
                    .sum::<f64>()
                    / n as f64;
                err += (total - 0.5 * (energy * 0.5 + 256.).log2()).clamp(-1.5, 1.5);
            }
            let blend = if cfg!(feature = "dstar-657") {
                0.65
            } else {
                0.8
            };
            desired += blend * err / 17.;
        }
        self.prev = recon;
        let g = minimize(64, |i| {
            let z = i as f64 - 46.;
            (8.85 + 0.15 * z + 0.006 * (z - 8.).max(0.).powi(2) - desired).abs()
        });
        wire(p, g, mask, ids)
    }
}

/// A one-frame lookahead stream. Hold only previous and pending PCM frames.
#[derive(Default)]
pub struct Short {
    prev: Option<Samples>,
    pending: Option<Samples>,
    prior: Option<f64>,
    tx: Tx,
}
impl Short {
    pub fn push(&mut self, s: Samples) -> Option<[u8; 9]> {
        let now = self.pending.replace(s)?;
        Some(self.emit(now, s))
    }
    pub fn finish(&mut self) -> Option<[u8; 9]> {
        let now = self.pending.take()?;
        Some(self.emit(now, [0; 160]))
    }
    fn emit(&mut self, now: Samples, future: Samples) -> [u8; 9] {
        let mut x = [0.; 480];
        if let Some(prev) = self.prev.replace(now) {
            x[..160].copy_from_slice(&prev.map(f64::from));
        }
        x[160..320].copy_from_slice(&now.map(f64::from));
        x[320..].copy_from_slice(&future.map(f64::from));
        let dc = mean(&x[160..320]);
        for t in &mut x {
            *t -= dc;
        }
        let (mut pitch, mut strength) = next::estimate(&x, self.prior);
        (pitch, strength) = pitch_path::track(&x, self.prior, pitch, strength, 1);
        // High-lag ambiguity on fricatives can otherwise create whistles.
        if pitch.is_some_and(|f| f > 300.) {
            pitch = None;
            strength = 0.;
        }
        self.prior = pitch;
        let ctx = next::Context {
            pitch,
            strength,
            flags: 79,
            contour: 0,
            refine: 0,
            x,
        };
        let f = pitch.unwrap_or(100.);
        let mut mask = 0;
        if pitch.is_some() {
            let bands = ctx.voicing(f, strength);
            let threshold = 0.25;
            for pair in bands.chunks_exact(2) {
                let score = pair.iter().map(|(w, p)| w * (p - threshold)).sum::<f64>();
                mask = 2 * mask + usize::from(score > 0.);
            }
        }
        self.tx.analyze(&now, f, mask, Some(&ctx))
    }
}

// Correct quantization in the reconstructed harmonic domain. The 23 basis
// vectors come from the local inverse transform, independent of the fitted data.
fn refine(ids: &mut [usize; 6], output: &mut [f64], target: &[f64], pred: &[f64], hz: f64) {
    let n = target.len();
    let weight = 0.55;
    let low = if cfg!(feature = "dstar-657") {
        0.25
    } else {
        1.
    };
    let peak = target
        .iter()
        .zip(pred)
        .map(|(a, b)| a + b)
        .fold(f64::NEG_INFINITY, f64::max);
    let w: Vector = target
        .iter()
        .zip(pred)
        .enumerate()
        .map(|(i, (a, b))| {
            let m = 2f64.powf(weight * (a + b - peak));
            let f = (i + 1) as f64 * hz;
            (0.18 + m) * (1. + low * (1000. / f).clamp(0.15, 3.))
        })
        .collect();
    let bases = &experimental::BASES[n - 10];
    for j in [0, 1, 2, 3, 4, 5, 0, 1] {
        let offset = [0, 3, 7, 11, 15, 19][j];
        let at = OFF[j] + ids[j];
        let old = &RESPONSE[at];
        let mut gram = [[0.; 4]; 4];
        let mut linear = [0.; 4];
        for a in 0..old.len() {
            for k in 0..n {
                let t = w[k] * bases[offset + a][k];
                linear[a] += 2. * (output[k] - target[k]) * t;
                for b in 0..old.len() {
                    gram[a][b] += bases[offset + b][k] * t;
                }
            }
        }
        let index = if old.len() == 3 {
            quadratic::<3>(j, old, &gram, &linear)
        } else {
            quadratic::<4>(j, old, &gram, &linear)
        };
        if index != ids[j] {
            for a in 0..old.len() {
                let delta = RESPONSE[OFF[j] + index][a] - old[a];
                for (t, b) in output.iter_mut().zip(&bases[offset + a]) {
                    *t += delta * b;
                }
            }
            ids[j] = index;
        }
    }
}

fn quadratic<const N: usize>(
    j: usize,
    old: &[f64],
    gram: &[[f64; 4]; 4],
    linear: &[f64; 4],
) -> usize {
    let book = &RESPONSE[OFF[j]..OFF[j + 1]];
    let old: &[f64; N] = old.try_into().unwrap();
    minimize(book.len(), |i| {
        let v: &[f64; N] = book[i].as_slice().try_into().unwrap();
        let delta: [f64; N] = std::array::from_fn(|k| v[k] - old[k]);
        let mut cost = 0.;
        for a in 0..N {
            let mut d = linear[a];
            for (g, &x) in gram[a].iter().zip(&delta) {
                d += g * x;
            }
            cost += delta[a] * d;
        }
        cost
    })
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn allocation() {
        for bit in 0..48 {
            let mut bits = [0; 48];
            bits[bit] = 1;
            let value = |idx: &[usize]| idx.iter().fold(0, |v, &i| 2 * v + usize::from(bits[i]));
            let frame = wire(
                value(&[0, 1, 2, 3, 4, 5, 47]),
                value(&[6, 7, 8, 9, 41, 42]),
                value(&[37, 38, 39, 40]),
                [
                    value(&[10, 11, 12, 13, 14, 15, 16, 43, 44]),
                    value(&[17, 18, 19, 20, 21, 45, 46]),
                    value(&[22, 23, 24, 25]),
                    value(&[26, 27, 28, 29]),
                    value(&[30, 31, 32, 33]),
                    value(&[34, 35, 36]),
                ],
            );
            let recovered = dstar::recover(&frame).unwrap();
            assert_eq!(recovered.bits, bits);
            assert_eq!(recovered.distances, [0, 0]);
        }
    }
    #[test]
    fn lookahead_and_drain() {
        for len in 0..=10 {
            let mut codec = Short::default();
            for j in 0..len {
                let frame = codec.push(std::array::from_fn(|i| (i * 1023 + j * 339) as i16));
                assert_eq!(frame.is_some(), j != 0);
                if let Some(f) = frame {
                    assert!(dstar::decode(&f).is_some());
                }
            }
            assert_eq!(codec.finish().is_some(), len != 0);
            assert!(codec.finish().is_none());
        }
    }
    #[test]
    fn shape_data() {
        assert_eq!(RESPONSE.len(), OFF[6]);
        for (i, row) in RESPONSE.iter().enumerate() {
            assert_eq!(row.len(), if i < 512 { 3 } else { 4 });
            assert!(row.iter().all(|x| x.is_finite()));
        }
        for n in 10..=56 {
            let target = vec![0.; n];
            let (mut ids, mut x) = fit(&target);
            refine(&mut ids, &mut x, &target, &target, 3700. / n as f64);
            assert_eq!(x.len(), n);
            assert!(x.iter().all(|s| s.is_finite()));
            assert!(mean(&x).abs() < 1e-8);
        }
    }
}
pub mod tracking;
