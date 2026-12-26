//! Local PCM analysis by synthesis. Only the selected receiver state survives.
use super::*;
use receive::Receiver;
const N: usize = 13;
type Bands = [f64; N];

#[derive(Clone, Copy, Default)]
struct Envelope {
    level: f64,
    bands: Bands,
}

fn measure(samples: &[i16]) -> Envelope {
    // Each 15 ms Hann window overlaps the next by 5 ms. Sample its
    // transform every 100 Hz, sharing power between adjacent bands.
    let mut data = [0.; 120];
    let mut level = 0.;
    for (j, &x) in samples.iter().enumerate() {
        let w = (PI * (j as f64 + 0.5) / 120.).sin();
        data[j] = f64::from(x) * w * w;
        level += data[j] * data[j];
    }
    let mut bands = [0.; N];
    for i in 1..=37 {
        let f = i as f64 * 100.;
        let x = next::energy(&data, f);
        let b = (((f + 550.) / 700.).ln() / ((3800f64 + 550.) / 700.).ln() * 12.).clamp(0., 12.);
        bands[b.floor() as usize] += x * (1. - b.fract());
        bands[b.ceil() as usize] += x * b.fract();
    }
    let sum = bands.iter().sum::<f64>();
    let level = 0.5 * (level / 45. + 64.).log2();
    for b in &mut bands {
        *b = level + 0.5 * ((*b + 500.) / (sum + N as f64 * 500.) + 0.0004).log2();
    }
    Envelope { level, bands }
}
fn envelopes(x: &Samples, last: &Samples, delay: usize) -> [Envelope; 2] {
    let mut buffer = [0i16; 200];
    let prior = 40 + delay;
    buffer[..prior].copy_from_slice(&last[160 - prior..]);
    buffer[prior..].copy_from_slice(&x[..160 - delay]);
    [measure(&buffer[..120]), measure(&buffer[80..])]
}
fn cost(
    goal: &[Envelope; 2],
    decoded: &[Envelope; 2],
    mut prev: Bands,
    trajectory: bool,
) -> (f64, Bands) {
    let mut score = 0.;
    for (a, b) in goal.iter().zip(decoded) {
        let level = b.level - a.level;
        let mut total = 0.;
        let mut norm = 0.;
        for (j, e) in prev.iter_mut().enumerate() {
            let d = b.bands[j] - a.bands[j];
            let weight = 0.24 + (0.52 * (a.bands[j] - a.level)).exp2();
            let movement = if trajectory {
                0.50 * (d - *e).powi(2)
            } else {
                0.
            };
            total += weight * ((d - 0.65 * level).powi(2) + movement);
            norm += weight;
            *e = d;
        }
        score += 0.5 * (total / norm + 0.36 * level * level);
    }
    (score, prev)
}

pub(super) struct Search {
    id: u8,
    delay: usize,
    decoder: Receiver,
    last_input: Samples,
    last_pcm: Samples,
    error: Bands,
}
impl Search {
    pub fn new(id: u8) -> Self {
        Self {
            id: match id {
                8 => 4,
                9 => 7,
                _ => id,
            },
            delay: if id >= 8 { 0 } else { 40 },
            decoder: Receiver::new(3, 0.).unwrap(),
            last_input: [0; 160],
            last_pcm: [0; 160],
            error: [0.; N],
        }
    }
    pub fn pick(&mut self, input: &Samples, v: Indices, x: &[f64], mags: &[f64]) -> Indices {
        let target = envelopes(input, &self.last_input, self.delay);
        let peak = mags.iter().copied().fold(0., f64::max);
        let weights: Vector = mags.iter().map(|m| 0.2 + (m / peak).sqrt()).collect();
        let norm = weights.iter().sum::<f64>();
        let line = |candidate| {
            expand(candidate, x.len())
                .iter()
                .enumerate()
                .map(|(j, a)| weights[j] * (a - x[j]).powi(2))
                .sum::<f64>()
                / norm
        };
        let baseline = line(v);
        let mut proposals = vec![(v, 0.)];
        if self.id != 3 {
            // Include the best alternative for each split, two on coarse books.
            for g in 0..6 {
                let old = experimental::get(v, g);
                let mut top = [(v, f64::INFINITY); 2];
                for &j in &power::NEAR[g][old] {
                    if j == old {
                        continue;
                    }
                    let mut trial = v;
                    experimental::set(&mut trial, g, j);
                    let extra = line(trial) - baseline;
                    if extra <= 0.09 + baseline * 0.30 {
                        if extra < top[0].1 {
                            top[1] = top[0];
                            top[0] = (trial, extra);
                        } else if extra < top[1].1 {
                            top[1] = (trial, extra);
                        }
                    }
                }
                proposals.extend(
                    top.into_iter()
                        .take(if g < 2 { 2 } else { 1 })
                        .filter(|(_, e)| e.is_finite()),
                );
            }
        }
        let mut best = f64::INFINITY;
        let mut winner = None;
        let mut evaluate = |trial: Indices, extra: f64| {
            let mut fork = self.decoder.fork_for_scoring();
            let pcm = fork.decode(Some(trial));
            let output = envelopes(&pcm, &self.last_pcm, 0);
            let (audio, err) = cost(&target, &output, self.error, self.id >= 5);
            let regularize = if self.id == 2 { 0.16 } else { 0.75 };
            let dg = PROFILE[1][trial.gain as usize] - PROFILE[1][v.gain as usize];
            let penalty = regularize * extra.max(0.)
                + 0.19 * dg * dg
                + if trial.voicing != v.voicing { 0.04 } else { 0. };
            let value = audio + penalty;
            if value < best {
                best = value;
                winner = Some((trial, extra, fork, pcm, err));
            }
            (value, trial, extra)
        };
        let mut current = (f64::INFINITY, v, 0.);
        for (trial, extra) in proposals {
            let result = evaluate(trial, extra);
            if result.0 < current.0 {
                current = result;
            }
        }
        if matches!(self.id, 3 | 4 | 6 | 7) {
            let base = current;
            for gain in v.gain.saturating_sub(1)..=(v.gain + 1).min(31) {
                if gain == v.gain {
                    continue;
                }
                let result = evaluate(Indices { gain, ..base.1 }, base.2);
                if result.0 < current.0 {
                    current = result;
                }
            }
        }
        if self.id == 7 {
            let mask = PROFILE[0][v.voicing as usize] as u8;
            for &voicing in &[0u8, 2, 4, 9, 8, 10, 12, 14, 16] {
                if (mask ^ (PROFILE[0][voicing as usize] as u8)).count_ones() != 1 {
                    continue;
                }
                evaluate(
                    Indices {
                        voicing,
                        ..current.1
                    },
                    current.2,
                );
            }
        }
        let (chosen, _, state, pcm, error) = winner.unwrap();
        self.decoder = state;
        self.last_input = *input;
        self.last_pcm = pcm;
        self.error = error;
        chosen
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use next::NextEncoder;
    fn mix() -> Vec<Samples> {
        let mut seed = 709u32;
        (0..52)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let phase = 2. * PI * (140. * t + 23. * t * t);
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed as i32 >> 19) as f64;
                    let wave = 3600.
                        * (phase.sin() + 0.6 * (3. * phase).sin() + 0.32 * (13. * phase).cos());
                    let offset = match j % 26 {
                        0..=6 => noise,
                        7..=12 => wave + noise,
                        13..=23 => wave,
                        _ => 0.,
                    };
                    ((1. + 0.68 * (31. * t).sin()) * offset) as i16
                })
            })
            .collect()
    }
    #[test]
    fn verify_fork() {
        let mut original = Receiver::new(3, 0.).unwrap();
        let mut enc = NextEncoder::air(2);
        let frames = mix();
        for (j, x) in frames.iter().enumerate() {
            let v = enc.encode79(x, frames.get(j + 1), 0);
            let mut rejected = original.fork_for_scoring();
            let mut fork = original.fork_for_scoring();
            rejected.decode(Some(Indices {
                voicing: 16,
                gain: 15,
                ..v
            }));
            assert_eq!(fork.decode(Some(v)), original.decode(Some(v)));
        }
    }
    #[test]
    fn committed_audio() {
        let frames = mix();
        let mut reference = NextEncoder::air(2);
        let mut variants: Vec<_> = (0..10).map(NextEncoder::listen).collect();
        let mut rx: Vec<_> = (0..10).map(|_| Receiver::new(3, 0.).unwrap()).collect();
        let mut other_local: Vec<_> = (0..10)
            .map(|_| Receiver::combined(256, 0.).unwrap())
            .collect();
        let mut errors = [[0.; 2]; 10];
        let mut previous = [[[0; 160]; 2]; 10];
        let mut changes = [0; 10];
        for (j, input) in frames.iter().enumerate() {
            let next = frames.get(j + 1);
            let base = reference.encode79(input, next, 0);
            let goal = envelopes(
                input,
                frames.get(j.wrapping_sub(1)).unwrap_or(&[0; 160]),
                40,
            );
            for (i, e) in variants.iter_mut().enumerate() {
                let v = e.encode79(input, next, 0);
                if i == 0 {
                    assert_eq!(v, base);
                }
                if v != base {
                    changes[i] += 1;
                }
                assert_eq!(v.pitch, base.pitch);
                if i < 7 || i == 8 {
                    assert_eq!(v.voicing, base.voicing);
                }
                assert!(v.protect().is_some());
                let pcm = rx[i].decode(Some(v));
                if let Some(ref search) = e.encoder.listener {
                    assert_eq!(pcm, search.last_pcm);
                }
                for (k, data) in [pcm, other_local[i].decode(Some(v))]
                    .into_iter()
                    .enumerate()
                {
                    let out = envelopes(&data, &previous[i][k], 0);
                    errors[i][k] += cost(&goal, &out, [0.; N], false).0;
                    previous[i][k] = data;
                }
            }
        }
        for (i, err) in errors.iter().enumerate() {
            eprintln!(
                "listen {i} changed {} of {}, mean loss [mask3, mask256] {:.4?}",
                changes[i],
                frames.len(),
                err.map(|x| x / frames.len() as f64)
            );
        }
        assert!(changes[1] > 0);
        for k in 0..2 {
            assert!(errors[4][k] < errors[0][k]);
            assert!(errors[7][k] < errors[0][k]);
        }
    }

    #[test]
    fn alignment() {
        let mut enc = NextEncoder::air(2);
        let mut dec = Receiver::new(3, 0.).unwrap();
        let input: Vec<Samples> = (0..100)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let a = 1. + 0.52 * (2. * PI * 5. * t).sin() + 0.29 * (2. * PI * 9. * t).cos();
                    (6500. * a * (2. * PI * 200. * t).sin()) as i16
                })
            })
            .collect();
        let output: Vec<_> = input
            .iter()
            .enumerate()
            .map(|(j, x)| dec.decode(Some(enc.encode79(x, input.get(j + 1), 0))))
            .collect();
        let rms = |v: &[i16]| v.iter().map(|&x| f64::from(x).powi(2)).sum::<f64>().sqrt();
        let eval = |lag: usize| {
            let (mut ab, mut aa, mut bb) = (0., 0., 0.);
            for i in (400..15400).step_by(40) {
                let a = rms(&input.as_flattened()[i..i + 80]);
                let b = rms(&output.as_flattened()[i + lag..i + lag + 80]);
                aa += a * a;
                bb += b * b;
                ab += a * b;
            }
            -ab / (aa * bb).sqrt()
        };
        let lag = best(121, eval);
        eprintln!(
            "AM alignment {lag} samples, similarity 0={} 40={} peak={}",
            -eval(0),
            -eval(40),
            -eval(lag)
        );
        assert!(lag < 40);
        assert!(eval(lag) <= eval(0));
    }
}
