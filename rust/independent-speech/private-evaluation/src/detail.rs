//! Post-quantization HOC search that leaves the Track 7 state untouched.
use super::*;
pub(super) struct Search {
    id: u8,
    actual: History,
    alternate: History,
}
impl Search {
    pub fn new(id: u8) -> Self {
        Self {
            id,
            actual: History::default(),
            alternate: History::default(),
        }
    }
    pub fn choose(&mut self, v: Indices, mags: &[f64]) -> Indices {
        let (hz, n) = shape(v.pitch);
        let mut target: Vector = mags.iter().map(|m| m.log2()).collect();
        center(&mut target);
        let peak = mags.iter().copied().fold(1., f64::max);
        let w: Vector = mags.iter().map(|m| 0.15 + (m / peak).sqrt()).collect();
        let score = |y: &[f64]| {
            let mut sum = 0.;
            for i in 0..n {
                let a = i.saturating_sub(1);
                let b = (i + 1).min(n - 1);
                let contrast = |x: &[f64]| x[i] - 0.5 * (x[a] + x[b]);
                let d = y[i] - target[i];
                let local = contrast(&target);
                let edge = contrast(y) - local;
                let prominence = local.clamp(0., 1.);
                let shaped = match self.id {
                    1 => (1. + 2.5 * prominence) * d * d,
                    2 => d * d + 0.95 * edge * edge,
                    _ => (1. + 1.2 * prominence) * d * d + 0.6 * edge * edge,
                };
                sum += shaped * w[i];
            }
            sum
        };
        let reconstruct = |h: &History, mask| {
            let mut y = h.prediction_mode(hz, n, mask);
            for (a, r) in y.iter_mut().zip(expand(v, n)) {
                *a += r;
            }
            y
        };
        let y = reconstruct(&self.actual, 0);
        let alt = (self.id == 5).then(|| reconstruct(&self.alternate, 2));
        let old = score(&y);
        let other = alt.as_ref().map_or(0., |r| score(r));
        let rms = predict::rms(&y).log2();
        let mut winner = v;
        let mut best = 0.012;
        let matrix = &experimental::BASES[n - 10];
        let mut start = 0;
        let mut out = y.clone();
        for (j, size) in blocks(n).into_iter().enumerate() {
            let range = start..start + size;
            start += size;
            let freq = (start as f64 - 0.5 * (size - 1) as f64) * hz;
            if size < 3
                || self.id == 3 && (freq > 1750. || !voiced(v.voicing as usize, freq))
                || self.id == 4 && (freq < 1500. || v.voicing == 16)
            {
                continue;
            }
            let entries = bank(j + 2);
            let current = v.hoc[j] as usize;
            for (code, entry) in entries.iter().enumerate() {
                if code == current {
                    continue;
                }
                for i in range.clone() {
                    out[i] = y[i]
                        + entry
                            .iter()
                            .zip(&entries[current])
                            .enumerate()
                            .map(|(k, (new, old))| (new - old) * matrix[7 + 4 * j + k][i])
                            .sum::<f64>();
                }
                let improvement = old - score(&out);
                if improvement <= best || (predict::rms(&out).log2() - rms).abs() > 0.085 {
                    continue;
                }
                let mut merit = improvement;
                if let Some(alt) = &alt {
                    let mut z = alt.clone();
                    for i in range.clone() {
                        z[i] += out[i] - y[i];
                    }
                    merit = merit.min(other - score(&z));
                }
                if merit > best {
                    best = merit;
                    winner = v;
                    winner.hoc[j] = code as u8;
                }
            }
            out[range.clone()].copy_from_slice(&y[range]);
        }
        self.actual.update(winner);
        if self.id == 5 {
            self.alternate.update_mode(winner, 2);
        }
        winner
    }
}
