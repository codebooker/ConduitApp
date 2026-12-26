//! Opt-in A/B experiment. The original coder remains the default.
use super::*;

pub(super) fn set(v: &mut Indices, group: usize, i: usize) {
    match group {
        0 => v.prba13 = i as u16,
        1 => v.prba47 = i as u8,
        _ => v.hoc[group - 2] = i as u8,
    }
}
pub(super) fn get(v: Indices, group: usize) -> usize {
    match group {
        0 => v.prba13 as usize,
        1 => v.prba47 as usize,
        _ => v.hoc[group - 2] as usize,
    }
}

// For fixed harmonic count, expansion is a linear combination of codebook
// vectors. Store the synthesis basis so candidates need only a dot product.
fn basis(n: usize) -> Vec<Vector> {
    let mut matrix = Vec::new();
    for k in 1..=23 {
        let mut r = [0.; 8];
        if k < 8 {
            r[k] = 1.;
        }
        let pairs = inverse(&r);
        let mut x = Vec::new();
        for (j, m) in blocks(n).into_iter().enumerate() {
            let mut c = vec![0.; m];
            c[0] = (pairs[2 * j] + pairs[2 * j + 1]) * 0.5;
            c[1] = (pairs[2 * j] - pairs[2 * j + 1]) / (2. * SQRT_2);
            if k >= 8 && (k - 8) / 4 == j && (k - 8) % 4 + 2 < m {
                c[(k - 8) % 4 + 2] = 1.;
            }
            x.extend(inverse(&c));
        }
        center(&mut x);
        matrix.push(x);
    }
    matrix
}
pub(super) static BASES: LazyLock<Vec<Vec<Vector>>> =
    LazyLock::new(|| (10..=56).map(basis).collect());

// Coordinate descent minimizes weighted log-magnitude error after synthesis.
// The current codeword is always included as the zero-change candidate.
pub(super) fn refine(v: &mut Indices, residual: &[f64], mags: &[f64]) {
    refine_pooled(v, residual, mags, &[])
}
pub(super) fn refine_pooled(v: &mut Indices, residual: &[f64], mags: &[f64], pool: &[Vector]) {
    let n = residual.len();
    let matrix = &BASES[n - 10];
    let peak = mags.iter().copied().fold(0., f64::max);
    let weights: Vector = mags.iter().map(|&m| 0.2 + (m / peak).sqrt()).collect();
    let mut error: Vector = expand(*v, n)
        .iter()
        .zip(residual)
        .map(|(a, b)| a - b)
        .collect();
    let project = |a: &[f64], row: &[f64]| a.iter().zip(row).map(|(x, y)| x * y).sum::<f64>();
    let projections: Vec<Vector> = if pool.is_empty() {
        vec![]
    } else {
        matrix
            .iter()
            .map(|x| pool.iter().map(|r| project(x, r)).collect())
            .collect()
    };
    for g in [0, 1, 2, 3, 4, 5, 0, 1] {
        let book = bank(g);
        let old = get(*v, g);
        let start = [0, 3, 7, 11, 15, 19][g];
        let b = &matrix[start..start + book[0].len()];
        let mut linear = [0.; 4];
        let mut gram = [[0.; 4]; 4];
        for (i, x) in b.iter().enumerate() {
            for j in 0..n {
                let t = weights[j] * x[j];
                linear[i] += 2. * error[j] * t;
                for (k, y) in b.iter().enumerate() {
                    gram[i][k] += t * y[j];
                }
            }
        }
        for (j, row) in pool.iter().enumerate() {
            let e = project(&error, row);
            for i in 0..b.len() {
                let t = projections[start + i][j];
                linear[i] += 2. * e * t;
                for k in 0..b.len() {
                    gram[i][k] += t * projections[start + k][j];
                }
            }
        }
        let mut best = old;
        let mut cost = 0.;
        for (idx, row) in book.iter().enumerate() {
            let mut d = [0.; 4];
            for i in 0..row.len() {
                d[i] = row[i] - book[old][i];
            }
            let mut z = 0.;
            for i in 0..row.len() {
                let mut q = linear[i];
                for j in 0..row.len() {
                    q += gram[i][j] * d[j];
                }
                z += q * d[i];
            }
            if z < cost {
                cost = z;
                best = idx;
            }
        }
        if best != old {
            set(v, g, best);
            for (i, x) in b.iter().enumerate() {
                let diff = book[best][i] - book[old][i];
                for j in 0..n {
                    error[j] += diff * x[j];
                }
            }
        }
    }
}

#[derive(Default)]
pub struct ExperimentalEncoder(Encoder);
impl ExperimentalEncoder {
    pub fn encode(&mut self, input: &Samples) -> Indices {
        self.0.encode_mode(input, SearchMode::Weighted)
    }
}

pub struct ExperimentalDecoder {
    history: History,
    level: f64,
    lost: u8,
    seed: u32,
    phase: f64,
    last_hz: f64,
    amps: [f64; 56],
    noise: [f64; 160],
}
impl Default for ExperimentalDecoder {
    fn default() -> Self {
        Self {
            history: History::default(),
            level: 1.,
            lost: 0,
            seed: 13,
            phase: 0.,
            last_hz: 0.,
            amps: [0.; 56],
            noise: [0.; 160],
        }
    }
}
impl ExperimentalDecoder {
    pub fn set_output_db(&mut self, db: f64) -> bool {
        if !(-60.0..=36.0).contains(&db) {
            return false;
        }
        self.level = 10f64.powf(db / 20.);
        true
    }
    pub fn decode_or_mute(&mut self, v: Option<Indices>) -> Samples {
        let Some(v) = v.filter(|v| v.bits().is_some()) else {
            self.amps.fill(0.);
            self.noise.fill(0.);
            self.last_hz = 0.;
            self.lost = self.lost.saturating_add(1);
            if self.lost >= 3 {
                self.history = History::default();
            }
            return [0; 160];
        };
        self.lost = 0;
        self.history.update(v);
        let h = &self.history;
        let hz = h.hz;
        let scale = self.level * h.g.exp2() / (h.log.len() as f64).sqrt();
        let mut next = [0.; 56];
        let mut noise = [0.; 320];
        // Spread each unvoiced harmonic's power across its pitch-wide band
        // on a 25 Hz grid. Random phases change independently every block.
        for (i, x) in h.log.iter().enumerate() {
            let f = hz * (i + 1) as f64;
            let amplitude = scale * x.exp2();
            let fraction = if voiced(v.voicing as usize, f) {
                0.07 * (f / 4000.).powi(2)
            } else {
                1.
            };
            next[i] = amplitude * (1. - fraction).sqrt();
            let low = ((f - hz * 0.5) / 25.).ceil() as usize;
            let high = (((f + hz * 0.5) / 25.).ceil() as usize).min(160);
            if low >= high || fraction == 0. {
                continue;
            }
            let a = amplitude * (fraction / (high - low) as f64).sqrt();
            for k in low..high {
                self.seed = self.seed.wrapping_mul(1664525).wrapping_add(1013904223);
                let angle = 2. * PI * self.seed as f64 / 4294967296.;
                let (mut s, mut c) = angle.sin_cos();
                let (sn, cs) = (2. * PI * k as f64 / 320.).sin_cos();
                for value in &mut noise {
                    *value += a * s;
                    (s, c) = (s * cs + c * sn, c * cs - s * sn);
                }
            }
        }
        if self.last_hz == 0. {
            self.last_hz = hz;
        }
        let mut out = [0; 160];
        for j in 0..160 {
            let theta = PI * (j as f64 + 0.5) / 320.;
            let (sn, cs) = theta.sin_cos();
            let mix = sn * sn;
            let step = self.last_hz + (hz - self.last_hz) * mix;
            let mut y = cs * self.noise[j] + sn * noise[j];
            for (i, (&prev, &now)) in self.amps.iter().zip(&next).enumerate() {
                if prev == 0. && now == 0. {
                    continue;
                }
                let k = (i + 1) as f64;
                let roll = ((4000. - k * step) / 160.).clamp(0., 1.);
                y += roll
                    * (prev + mix * (now - prev))
                    * (self.phase * k + ((i * i) % 67) as f64 * (2. * PI / 67.)).sin();
            }
            self.phase = (self.phase + 2. * PI * step / 8000.) % (2. * PI);
            out[j] = y.round() as i16;
        }
        self.last_hz = hz;
        self.noise.copy_from_slice(&noise[160..]);
        self.amps = next;
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn envelope(f: f64, vowel: usize) -> f64 {
        let (f1, f2) = [(730., 1090.), (270., 2290.), (300., 870.), (530., 1840.)][vowel];
        let peak = |center: f64, bw: f64| 1. / (1. + ((f - center) / bw).powi(2));
        (0.05 + peak(f1, 110.) + 0.65 * peak(f2, 150.) + 0.28 * peak(2800., 220.))
            / (1. + f / 1800.)
    }
    #[test]
    fn spectral_score() {
        let mut old = 0.;
        let mut new = 0.;
        let mut denominator = 0.;
        for n in 10..=56 {
            for vowel in 0..4 {
                let mags: Vector = (1..=n)
                    .map(|j| envelope(3700. * j as f64 / n as f64, vowel))
                    .collect();
                let mut x: Vector = mags.iter().map(|x| x.log2()).collect();
                center(&mut x);
                let (prba13, prba47, hoc) = quantize(&x);
                let mut v = Indices {
                    pitch: 50,
                    voicing: 0,
                    gain: 0,
                    prba13,
                    prba47,
                    hoc,
                };
                let peak = mags.iter().copied().fold(0., f64::max);
                let w: Vector = mags.iter().map(|m| 0.2 + (m / peak).sqrt()).collect();
                denominator += w.iter().sum::<f64>();
                let score = |v| {
                    expand(v, n)
                        .iter()
                        .enumerate()
                        .map(|(i, d)| ((d - x[i]) * 20. * 2f64.log10()).powi(2) * w[i])
                        .sum::<f64>()
                };
                let before = score(v);
                refine(&mut v, &x, &mags);
                let after = score(v);
                assert!(after <= before + 1e-8);
                old += before;
                new += after;
            }
        }
        eprintln!(
            "weighted log RMS across 188 spectra: {:.4} -> {:.4} dB",
            (old / denominator).sqrt(),
            (new / denominator).sqrt()
        );
        assert!(new < old);
    }
    #[test]
    fn vowel_audio() {
        let mut old = Encoder::default();
        let mut new = ExperimentalEncoder::default();
        let mut decoder = ExperimentalDecoder::default();
        let mut err = [0.; 2];
        let mut total = 0.;
        let mut count = 0;
        for hz in [100., 150., 200., 250.] {
            for vowel in 0..4 {
                let n = (3700. / hz) as usize;
                let mags: Vector = (1..=n).map(|j| envelope(hz * j as f64, vowel)).collect();
                let peak = mags.iter().copied().fold(0., f64::max);
                let mut logs: Vector = mags.iter().map(|m| m.log2()).collect();
                center(&mut logs);
                let input = std::array::from_fn(|i| {
                    (mags
                        .iter()
                        .enumerate()
                        .map(|(j, m)| {
                            m * (2. * PI * hz * (1 + j) as f64 * i as f64 / 8000.
                                + 0.13 * (j * j) as f64)
                                .sin()
                        })
                        .sum::<f64>()
                        * 4000.) as i16
                });
                for k in 0..10 {
                    old.encode(&input);
                    let v = new.encode(&input);
                    let y = decoder.decode_or_mute(Some(v));
                    assert!(y.iter().any(|&x| x != 0));
                    if k < 2 {
                        continue;
                    }
                    for (j, &l) in logs.iter().enumerate() {
                        let w = 0.2 + (mags[j] / peak).sqrt();
                        total += w;
                        for (i, h) in [&old.history, &new.0.history].iter().enumerate() {
                            let q = h.log[j.min(h.log.len() - 1)];
                            err[i] += w * ((q - l) * 20. * 2f64.log10()).powi(2);
                        }
                    }
                    count += 1;
                }
            }
        }
        eprintln!(
            "PCM frames {count}: weighted log RMS {:.4} -> {:.4} dB",
            (err[0] / total).sqrt(),
            (err[1] / total).sqrt()
        );
        assert!(err[1] < err[0]);
    }
    #[test]
    fn mute_and_noise() {
        let mut old = Decoder::default();
        let mut new = ExperimentalDecoder::default();
        let mut n = Encoder::default();
        let mut seed = 3u32;
        let mut x = [Vec::new(), Vec::new()];
        for _ in 0..100 {
            let input = std::array::from_fn(|_| {
                seed = seed.wrapping_mul(22695477).wrapping_add(1);
                (seed >> 16) as i16 / 6
            });
            let v = n.encode(&input);
            x[0].extend(old.decode_or_mute(Some(v)));
            x[1].extend(new.decode_or_mute(Some(v)));
        }
        let mut scores = Vec::new();
        for v in &x {
            let z: Vector = v.iter().map(|&x| x as f64).collect();
            let energy = z.iter().map(|a| a * a).sum::<f64>();
            let corr = |lag| {
                z.iter()
                    .zip(z.iter().skip(lag))
                    .map(|(a, b)| a * b)
                    .sum::<f64>()
                    / energy
            };
            let rms = ((20..=140).map(|lag| corr(lag).powi(2)).sum::<f64>() / 121.).sqrt();
            eprintln!(
                "noise RMS {:.1}, autocorrelation RMS {:.5}",
                (energy / z.len() as f64).sqrt(),
                rms
            );
            assert!(energy > 0.);
            scores.push(rms);
        }
        assert!(scores[1] < scores[0]);
        assert_eq!(new.decode_or_mute(None), [0; 160]);
    }
}

#[derive(Default)]
pub struct OnsetEncoder(Encoder);
impl OnsetEncoder {
    pub fn encode(&mut self, input: &Samples) -> Indices {
        self.0.encode_mode(input, SearchMode::Onset)
    }
}
pub(super) fn onset_start(input: &Samples) -> usize {
    let mut e = [0.; 8];
    for (i, &x) in input.iter().enumerate() {
        e[i / 20] += (x as f64).powi(2);
    }
    let peak = e.iter().copied().fold(0., f64::max);
    if peak < 20. * 64. * 64. || e[0].max(e[1]) * 16. >= peak {
        return 0;
    }
    let block = e.iter().position(|&v| v >= peak / 16.).unwrap_or(0);
    if block < 2 {
        return 0;
    }
    (20 * block).min(120)
}
pub(super) fn onset_pitch(x: &[i16]) -> Option<f32> {
    // Require two complete repetitions and a strong local maximum.
    let mut last = 0.;
    let mut before = 0.;
    for lag in 19..=x.len() / 2 + 1 {
        let (mut a, mut b) = (0., 1.);
        for (&u, &v) in x.iter().zip(&x[lag..]) {
            let (u, v) = (u as f64, v as f64);
            a += 2. * u * v;
            b += u * u + v * v;
        }
        let now = a / b;
        if lag > 20 && last > 0.91 && last > before && last >= now {
            return Some(8000. / (lag - 1) as f32);
        }
        before = last;
        last = now;
    }
    None
}

#[cfg(test)]
mod attack_tests {
    use super::*;
    #[test]
    fn attacks() {
        let mut hits = [0; 2];
        let mut voiced_hits = [0; 2];
        let mut envelope_error = [0.; 2];
        let mut frames = 0;
        let mut errors = [0.; 2];
        for start in [40, 60, 80, 100, 120] {
            for hz in [160., 200., 250., 320., 400.] {
                if (160 - start) as f64 * hz < 16000. {
                    continue;
                }
                for phase in [0., 0.73, 1.83, 2.6] {
                    let x = std::array::from_fn(|i| {
                        if i < start {
                            return 0;
                        }
                        let a = 2. * PI * i as f64 * hz / 8000. + phase;
                        (4500. * a.sin() + 2500. * (2. * a).sin() + 1800. * (3. * a).sin()) as i16
                    });
                    let mut base = ExperimentalEncoder::default();
                    let mut onset = OnsetEncoder::default();
                    base.encode(&[0; 160]);
                    onset.encode(&[0; 160]);
                    for (k, v) in [base.encode(&x), onset.encode(&x)].into_iter().enumerate() {
                        if voiced(v.voicing as usize, hz) {
                            voiced_hits[k] += 1;
                        }
                        let h = if k == 0 {
                            &base.0.history
                        } else {
                            &onset.0.history
                        };
                        for (j, target) in [4500f64, 2500., 1800.].into_iter().enumerate().skip(1) {
                            envelope_error[k] +=
                                (h.log[j] - h.log[0] - (target / 4500.).log2()).abs();
                        }
                        let err = (pitch_center(v.pitch).unwrap() - hz).abs() / hz;
                        errors[k] += err;
                        if err < 0.05 {
                            hits[k] += 1;
                        }
                    }
                    frames += 1;
                }
            }
        }
        eprintln!(
            "pitch within 5 percent: {hits:?} of {frames}, mean relative errors {:?}",
            errors.map(|e| e / frames as f64)
        );
        eprintln!(
            "fundamental voiced {voiced_hits:?}, relative harmonic log errors {envelope_error:?}"
        );
        assert!(hits[1] >= hits[0] && voiced_hits[1] > voiced_hits[0]);
    }
    #[test]
    fn steady() {
        let mut base = ExperimentalEncoder::default();
        let mut onset = OnsetEncoder::default();
        for f in [110., 150., 200., 320.] {
            let x =
                std::array::from_fn(|i| (5000. * (2. * PI * i as f64 * f / 8000.).sin()) as i16);
            assert_eq!(base.encode(&x), onset.encode(&x));
        }
    }
}

/// Onset voicing alone, with the candidate's unchanged spectral window.
#[derive(Default)]
pub struct VoicingEncoder(Encoder);
impl VoicingEncoder {
    pub fn encode(&mut self, input: &Samples) -> Indices {
        self.0.encode_mode(input, SearchMode::Voicing)
    }
}

#[cfg(test)]
mod voicing_only_tests {
    use super::*;
    #[test]
    fn only_voicing_can_change() {
        let mut candidate = ExperimentalEncoder::default();
        let mut voicing = VoicingEncoder::default();
        let mut onset = OnsetEncoder::default();
        let mut seed = 17u32;
        let mut differences = 0;
        let mut spectra = 0;
        for j in 0..120 {
            let input = std::array::from_fn(|i| {
                if j % 2 == 0 || i < 80 {
                    0
                } else if j % 4 == 1 {
                    let t = 2. * PI * 200. * i as f64 / 8000.;
                    (4500. * t.sin() + 2500. * (2. * t).sin() + 1800. * (3. * t).sin()) as i16
                } else {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    (seed >> 16) as i16 / 5
                }
            });
            let a = candidate.encode(&input);
            let b = voicing.encode(&input);
            let c = onset.encode(&input);
            differences += usize::from(a.voicing != b.voicing);
            spectra += usize::from((a.hoc, a.prba13, a.prba47) != (c.hoc, c.prba13, c.prba47));
            assert_eq!(
                Indices {
                    voicing: b.voicing,
                    ..a
                },
                b
            );
            assert_eq!(b.voicing, c.voicing);
            assert_eq!(candidate.0.history.log, voicing.0.history.log);
            assert_eq!(candidate.0.history.g, voicing.0.history.g);
        }
        eprintln!(
            "out of 120 frames: {differences} voicing changes, {spectra} full onset spectral changes"
        );
        assert!(differences > 0 && spectra > 0);
    }
}

// Rerank nearby indices by the actual reconstructed amplitude envelope,
// normalizing away the gain parameter. Peak errors matter disproportionately
// in amplitude space, while a log penalty protects quieter bands.
pub(super) fn rerank(v: &mut Indices, residual: &[f64], mags: &[f64]) {
    let n = mags.len();
    let matrix = &BASES[n - 10];
    let norm = mags.iter().map(|x| x * x).sum::<f64>().sqrt().max(1e-8);
    let target: Vector = mags.iter().map(|x| x / norm).collect();
    let mut error: Vector = expand(*v, n)
        .iter()
        .zip(residual)
        .map(|(a, b)| a - b)
        .collect();
    let score = |err: &[f64]| {
        let mut dot = 0.;
        let mut power = 0.;
        let mut log = 0.;
        for (&e, &m) in err.iter().zip(&target) {
            let a = m * e.exp2();
            power += a * a;
            dot += a * m;
            log += (0.15 + m) * e * e;
        }
        2. * (1. - dot / power.sqrt().max(1e-12)) + 0.4 * log / n as f64
    };
    let mut cost = score(&error);
    let mut change = [0.; 56];
    for group in [0, 1, 2, 3, 4, 5, 0, 1] {
        let old = get(*v, group);
        let book = bank(group);
        let start = [0, 3, 7, 11, 15, 19][group];
        let basis = &matrix[start..start + book[old].len()];
        let mut chosen = old;
        // Order the large split books by proximity to the starting vector.
        let mut distances: Vec<_> = book
            .iter()
            .enumerate()
            .map(|(i, row)| {
                (
                    i,
                    row.iter()
                        .zip(&book[old])
                        .map(|(a, b)| (a - b) * (a - b))
                        .sum::<f64>(),
                )
            })
            .collect();
        if distances.len() > 24 {
            distances.select_nth_unstable_by(24, |a, b| a.1.total_cmp(&b.1));
            distances.truncate(24);
        }
        for (index, _) in distances {
            if index == old {
                continue;
            }
            change[..n].copy_from_slice(&error);
            for (k, x) in basis.iter().enumerate() {
                let d = book[index][k] - book[old][k];
                for j in 0..n {
                    change[j] += d * x[j];
                }
            }
            let trial = score(&change[..n]);
            if trial < cost {
                cost = trial;
                chosen = index;
            }
        }
        if chosen != old {
            set(v, group, chosen);
            for (k, x) in basis.iter().enumerate() {
                let d = book[chosen][k] - book[old][k];
                for j in 0..n {
                    error[j] += d * x[j];
                }
            }
        }
    }
}
