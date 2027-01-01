//! One-frame candidate with causal rumble rejection and multicycle pitch checks.
use super::*;

#[derive(Default)]
struct HighPass {
    memory: [f64; 2],
}
impl HighPass {
    fn process(&mut self, pcm: &mut Samples, cut: f64) {
        if cut == 0. {
            return;
        }
        let k = (PI * cut / 8000.).tan();
        let b = 1. / (1. + SQRT_2 * k + k * k);
        let a1 = 2. * (k * k - 1.) * b;
        let a2 = (1. - SQRT_2 * k + k * k) * b;
        for sample in pcm {
            let t = b * f64::from(*sample);
            let y = t + self.memory[0];
            self.memory = [self.memory[1] - 2. * t - a1 * y, t - a2 * y];
            *sample = y.round() as i16;
        }
    }
}

// Require persistence over several periods. A single cycle of low-frequency
// noise can yield a large correlation at the shortest candidate lag.
fn coherence(x: &[f64; 480], hz: f64, count: usize) -> f64 {
    let lag = 8000. * count as f64 / hz;
    if lag > 300. {
        return 0.;
    }
    let sample = |t: f64| {
        let i = t as usize;
        x[i] + (x[i + 1] - x[i]) * t.fract()
    };
    let (mut left, mut right, mut cross) = (1., 1., 0.);
    for i in 160..320 {
        let a = sample(i as f64 - lag / 2.);
        let b = sample(i as f64 + lag / 2.);
        left += a * a;
        right += b * b;
        cross += a * b;
    }
    2. * cross / (left + right)
}

#[cfg(feature = "dstar-657")]
#[derive(Default)]
struct Contour {
    previous: f64,
    register: f64,
    adjusted: u8,
}

#[cfg(feature = "dstar-657")]
impl Contour {
    fn update(&mut self, x: &[f64; 480], raw: f64, strength: f64, voiced: bool) -> f64 {
        if !voiced {
            self.previous = 0.;
            self.adjusted = 0;
            return raw;
        }
        let distance = |a: f64, b: f64| (a / b).log2().abs();
        let energy = |at: usize| x[at..at + 160].iter().map(|v| v * v).sum::<f64>();
        let level = energy(160);
        let fading = energy(0) > level * 1.6 || energy(320) < level * 0.25;
        let old = self.previous;
        let center = self.register;
        let attack = old == 0.;
        let mut hz = raw;

        // A new syllable can start on a harmonic. Check a second window
        // 12 ms later using only samples already in the one-frame lookahead.
        if !fading
            && (attack || distance(old, raw) > 0.35 || center == 0. || distance(raw, center) > 0.65)
        {
            let mut later = [0.; 480];
            later[..384].copy_from_slice(&x[96..]);
            if let (Some(f), confidence) = next::star_pitch(&later, None) {
                let jump = distance(f, raw);
                let closer = center > 0. && distance(center, f) + 0.34 < distance(center, raw);
                let octave = (jump - 1.).abs() < 0.2;
                if jump > 0.41
                    && (attack || (closer && distance(f, old) < 0.35))
                    && confidence > 0.5
                    && (closer || (octave && f > raw) || strength < 0.35)
                {
                    hz = f;
                }
            }
        }

        // Ease weak transitions in log frequency. Release on sustained
        // confident changes, and bound the correction even for weak speech.
        let release = self.adjusted >= 4 || (self.adjusted >= 2 && strength > 0.95);
        if !attack && !release && distance(hz, old) > 0.32 {
            let weight: f64 = if fading && strength < 0.65 {
                0.16
            } else if distance(hz, old) < 0.65 {
                0.62
            } else {
                0.35
            };
            let weight = if self.adjusted > 0 {
                weight.max(0.42)
            } else {
                weight
            };
            hz = old * (hz / old).powf(weight);
        }
        if strength > 0.6 && !fading {
            self.register = if center == 0. {
                raw
            } else {
                center + 0.075 * (raw - center)
            };
        }
        self.adjusted = if distance(raw, hz) > 0.22 {
            self.adjusted.saturating_add(1)
        } else {
            0
        };
        self.previous = hz;
        hz
    }
}

#[derive(Default)]
pub struct Tracking {
    filter: HighPass,
    history: Short,
    mask: usize,
    #[cfg(feature = "dstar-656")]
    corrected: bool,
    #[cfg(feature = "dstar-657")]
    contour: Contour,
}
impl Tracking {
    pub fn push(&mut self, mut pcm: Samples, cut: f64, mode: u8) -> Option<[u8; 9]> {
        self.filter.process(&mut pcm, cut);
        let now = self.history.pending.replace(pcm)?;
        Some(self.emit(now, pcm, mode))
    }
    pub fn finish(&mut self, mode: u8) -> Option<[u8; 9]> {
        let now = self.history.pending.take()?;
        Some(self.emit(now, [0; 160], mode))
    }
    fn emit(&mut self, now: Samples, future: Samples, mode: u8) -> [u8; 9] {
        let h = &mut self.history;
        let mut x = [0.; 480];
        if let Some(prev) = h.prev.replace(now) {
            x[..160].copy_from_slice(&prev.map(f64::from));
        }
        x[160..320].copy_from_slice(&now.map(f64::from));
        x[320..].copy_from_slice(&future.map(f64::from));
        let dc = mean(&x[160..320]);
        for s in &mut x {
            *s -= dc;
        }
        #[cfg(feature = "dstar-656")]
        let (f, r) = next::star_pitch(&x, h.prior);
        #[cfg(not(feature = "dstar-656"))]
        let (f, r) = next::estimate_impl::<true>(&x, h.prior);
        let (mut pitch, mut strength) =
            pitch_path::track_impl::<true>(&x, h.prior, f, r, if mode & 2 != 0 { 9 } else { 1 });
        if let Some(hz) = pitch {
            let stable = h.prior.is_some_and(|p| (p / hz).log2().abs() < 0.13);
            let periodic = if hz > 200. {
                0.5 * coherence(&x, hz, 2) + 0.5 * coherence(&x, hz, 3)
            } else {
                coherence(&x, hz, 2)
            };
            let minimum = if hz > 300. {
                if mode & 1 == 0 { 1.1 } else { 0.48 }
            } else if mode & 4 != 0 && hz > 210. {
                0.29
            } else {
                -2.
            };
            if periodic < minimum - if stable { 0.1 } else { 0. } {
                pitch = None;
                strength = 0.;
            } else if mode & 8 != 0 && stable {
                let old = h.prior.unwrap();
                let w = 0.23 * (1. - strength * 0.6);
                pitch = Some(hz * (old / hz).powf(w));
            }
        }
        // A weak upper partial can briefly displace a low fundamental.
        // Require positive support near the previous period. Never hold a
        // correction for consecutive frames across a real pitch change.
        #[cfg(feature = "dstar-656")]
        if !std::mem::take(&mut self.corrected)
            && let (Some(old), Some(hz)) = (h.prior, pitch)
            && hz > old * 1.38
            && strength < 0.8
        {
            let mut best = 0.15;
            for lag in 20..=124 {
                let f = 8000. / lag as f64;
                let distance = (f / old).log2().abs();
                if distance <= 0.26 {
                    let evidence = next::periodicity(&x, lag) - 0.45 * distance;
                    if evidence > best {
                        best = evidence;
                        pitch = Some(f);
                        self.corrected = true;
                    }
                }
            }
        }
        h.prior = pitch;
        let ctx = next::Context {
            pitch,
            strength,
            flags: 79,
            refine: 0,
            contour: 0,
            x,
        };
        let hz = pitch.unwrap_or(100.);
        let mut mask = 0;
        if pitch.is_some() {
            let mut bands = ctx.voicing_impl::<true>(hz, strength);
            if mode & 16 != 0 {
                bands = phase::adjust(1, &ctx, bands);
            }
            for (i, pair) in bands.chunks_exact(2).enumerate() {
                let prev = self.mask & (8 >> i) != 0;
                let threshold = if mode & 32 != 0 {
                    if prev { 0.15 } else { 0.32 }
                } else {
                    0.25
                };
                let score = pair.iter().map(|(w, p)| w * (p - threshold)).sum::<f64>();
                mask = mask * 2 + usize::from(score > 0.);
            }
        }
        // Keep pitch-path and voicing decisions independent of output smoothing.
        #[cfg(feature = "dstar-657")]
        let hz = self.contour.update(&ctx.x, hz, strength, mask & 8 != 0);
        self.mask = mask;
        let frame = h.tx.analyze(&now, hz, mask, Some(&ctx));
        if mode & 192 == 0 {
            return frame;
        }
        rescore(&mut h.tx, frame, &ctx, mode >> 6)
    }
}

// Compare local alternatives using acoustic energy rather than coefficient
// distance alone. Limit candidates to avoid a full combinatorial search.
fn rescore(tx: &mut Tx, frame: [u8; 9], ctx: &next::Context, mode: u8) -> [u8; 9] {
    let bits = dstar::decode(&frame).unwrap();
    let value = |idx: &[usize]| idx.iter().fold(0, |v, &i| 2 * v + usize::from(bits[i]));
    let pitch = value(&[0, 1, 2, 3, 4, 5, 47]);
    let gain = value(&[6, 7, 8, 9, 41, 42]);
    let mask = value(&[37, 38, 39, 40]);
    let mut ids = [
        value(&[10, 11, 12, 13, 14, 15, 16, 43, 44]),
        value(&[17, 18, 19, 20, 21, 45, 46]),
        value(&[22, 23, 24, 25]),
        value(&[26, 27, 28, 29]),
        value(&[30, 31, 32, 33]),
        value(&[34, 35, 36]),
    ];
    let scalar = |g: usize| {
        let z = g as f64 - 46.;
        8.85 + 0.15 * z + 0.006 * (z - 8.).max(0.).powi(2)
    };
    let f = 417.89 * (-0.015086 * pitch as f64).exp();
    let n = tx.prev.len();
    let bases = &experimental::BASES[n - 10];
    let (wide, narrow) = modulation::measure(&ctx.x[160..320], true);
    let centers = [
        175., 325., 475., 650., 840., 1050., 1275., 1500., 1820., 2190., 2620., 3110., 3570., 756.,
        952., 190., 270.,
    ];
    let mut matrix = vec![];
    for (j, &center) in centers.iter().enumerate() {
        let width = if j < 13 {
            255. + 0.088 * center
        } else {
            125. + 0.085 * center
        };
        for i in 0..n {
            let overlap = 1. - ((i + 1) as f64 * f - center).abs() / width;
            if overlap > 0. {
                matrix.push((j, i, overlap * 0.5 / n as f64));
            }
        }
    }
    let initial = tx.prev.clone();
    let peak = initial.iter().copied().fold(f64::NEG_INFINITY, f64::max);
    let harmonic_weight: Vector = initial
        .iter()
        .map(|&x| 0.25 + ((x - peak) * 0.6).exp2())
        .collect();
    let mut power = [0.; 56];
    let mut evaluate = |shape: &[f64]| {
        let mut envelope = [0.; 17];
        let mut delta = 0.;
        for i in 0..n {
            power[i] = (2. * (shape[i] + scalar(gain))).exp2();
            delta += harmonic_weight[i] * (shape[i] - initial[i]).powi(2);
        }
        for &(j, i, w) in &matrix {
            envelope[j] += w * power[i];
        }
        let mut error = 0.;
        let mut squared = 0.;
        for (j, x) in envelope.iter().enumerate() {
            let actual = if j < 13 { wide[j] } else { narrow[j - 13] };
            let e = (actual - 0.5 * (x + 256.).log2()).clamp(-2., 2.);
            error += e;
            squared += e * e;
        }
        let shift = error / 17.;
        let amount = match mode {
            1 => 1.6,
            2 => 0.5,
            _ => 0.16,
        };
        (
            squared - 0.9 * error * shift + amount * delta * 24. / n as f64,
            shift,
        )
    };
    let mut score = evaluate(&tx.prev);
    let mut candidate = [0.; 56];
    let mut winner = [0.; 56];
    for j in [0, 1, 2, 3, 4, 5] {
        let old = &RESPONSE[OFF[j] + ids[j]];
        let mut local = [(f64::MAX, 0usize); 7];
        for index in OFF[j]..OFF[j + 1] {
            if index == OFF[j] + ids[j] {
                continue;
            }
            let distance = RESPONSE[index]
                .iter()
                .zip(old)
                .map(|(a, b)| (a - b).powi(2))
                .sum();
            let pos = local.partition_point(|(d, _)| *d < distance);
            if pos < 7 {
                local[pos..].rotate_right(1);
                local[pos] = (distance, index);
            }
        }
        let mut code = ids[j];
        for (_, index) in local {
            candidate[..n].copy_from_slice(&tx.prev);
            for (k, (&a, &b)) in RESPONSE[index].iter().zip(old).enumerate() {
                for (v, &d) in candidate[..n]
                    .iter_mut()
                    .zip(&bases[[0, 3, 7, 11, 15, 19][j] + k])
                {
                    *v += (a - b) * d;
                }
            }
            let trial = evaluate(&candidate[..n]);
            if trial.0 < score.0 {
                score = trial;
                code = index - OFF[j];
                winner[..n].copy_from_slice(&candidate[..n]);
            }
        }
        if code != ids[j] {
            ids[j] = code;
            tx.prev.copy_from_slice(&winner[..n]);
        }
    }
    let g = best(64, |i| (scalar(i) - scalar(gain) - 0.72 * score.1).abs());
    wire(pitch, g, mask, ids)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(feature = "dstar-656")]
    #[test]
    fn mobile_pitch_follows_sustained_register_change() {
        let mut track = Tracking::default();
        for block in 0..32 {
            let hz = if block < 16 { 75. } else { 270. };
            let samples = std::array::from_fn(|i| {
                let phase = (block * 160 + i) as f64 * 2. * PI * hz / 8000.;
                (3500. * (phase.sin() + 0.45 * (2. * phase).sin())) as i16
            });
            let output = track.push(samples, 60., 33);
            assert_eq!(output.is_none(), block == 0);
            if (4..16).contains(&block) || block >= 20 {
                let b = dstar::decode(&output.unwrap()).unwrap();
                let p = [0, 1, 2, 3, 4, 5, 47]
                    .into_iter()
                    .fold(0, |v, i| 2 * v + b[i]);
                let actual = 417.89 * (-0.015086 * p as f64).exp();
                assert!((actual / hz - 1.).abs() < 0.03, "{actual} {hz}");
            }
        }
    }
    #[cfg(feature = "dstar-657")]
    #[test]
    fn contour_releases_on_silence_and_strong_register_changes() {
        let mut contour = Contour::default();
        let x = [0.; 480];
        assert_eq!(contour.update(&x, 110., 1., true), 110.);
        let transient = contour.update(&x, 220., 0.2, true);
        assert!(transient > 110. && transient < 150.);
        contour.update(&x, 220., 1., true);
        assert_eq!(contour.update(&x, 220., 1., true), 220.);
        assert_eq!(contour.update(&x, 100., 0., false), 100.);
        assert_eq!(contour.update(&x, 80., 1., true), 80.);
    }

    #[test]
    fn multicycle_pitch_and_delay() {
        for frequency in [85., 130., 175., 230., 280., 315., 340., 365., 380.] {
            let mut track = Tracking::default();
            for block in 0..8 {
                let pcm = std::array::from_fn(|i| {
                    let phase = (block * 160 + i) as f64 * 2. * PI * frequency / 8000.;
                    let signal = (1..(3650. / frequency) as usize)
                        .map(|k| {
                            let h = k as f64;
                            (phase * h + 0.37 * h * h).sin() / h.powf(0.7)
                        })
                        .sum::<f64>();
                    (2500. * signal) as i16
                });
                let packet = track.push(pcm, 100., 33);
                assert_eq!(packet.is_none(), block == 0);
                if block >= 3 {
                    let bits = dstar::decode(&packet.unwrap()).unwrap();
                    let p = [0, 1, 2, 3, 4, 5, 47]
                        .into_iter()
                        .fold(0, |v, i| 2 * v + bits[i]);
                    let hz = 417.89 * (-0.015086 * p as f64).exp();
                    assert!((frequency / hz - 1.).abs() < 0.012, "{frequency} {hz}");
                    assert_eq!(bits[37], 1);
                }
            }
            assert!(track.finish(33).is_some());
            assert!(track.finish(33).is_none());
        }
    }
}
