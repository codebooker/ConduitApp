//! Diagnostic fixed-depth spectral rollout. No change in live encoder delay.
use super::*;
use next::{Context, NextEncoder};
use std::collections::VecDeque;

pub(super) struct Preview {
    mags: Vector,
    shape: Vector,
    pitch: u8,
    voicing: u8,
    ctx: Context,
}
#[derive(Default)]
pub(super) struct Search {
    pub capture: bool,
    pub id: u8,
    pub future: VecDeque<Preview>,
}

impl Preview {
    // The pitch and voicing front end is independent of quantized shape.
    // Re-run the history-dependent part from the candidate's actual state.
    fn advance(&self, h: &mut History) -> Vector {
        let (hz, n) = shape(self.pitch);
        let mut x = self.shape.clone();
        predict::adjust(4, &mut x, hz, h, &mut History::default());
        for (v, p) in x.iter_mut().zip(h.prediction_mode(hz, n, 0)) {
            *v -= p;
        }
        let (prba13, prba47, hoc) = quantize(&x);
        let mut v = Indices {
            prba13,
            prba47,
            hoc,
            pitch: self.pitch,
            voicing: self.voicing,
            gain: 0,
        };
        experimental::refine(&mut v, &x, &self.mags);
        let mut air = power::Tracker::default();
        air.mask = 2;
        air.air = 2;
        air.search(&mut v, &x, &self.mags, h, &self.ctx);
        h.update(v);
        expand(v, n).iter().zip(x).map(|(a, b)| a - b).collect()
    }
}
fn loss(err: &[f64], mags: &[f64]) -> f64 {
    let peak = mags.iter().copied().fold(0., f64::max);
    let (mut z, mut w) = (0., 0.);
    for (e, m) in err.iter().zip(mags) {
        let weight = 0.2 + (m / peak).sqrt();
        z += weight * e * e;
        w += weight;
    }
    z / w
}
fn slope_error(prior: &[f64], hz0: f64, now: &[f64], hz: f64) -> f64 {
    let a = motion::smooth(prior, hz0);
    let b = motion::smooth(now, hz);
    let mut d: Vector = b
        .iter()
        .enumerate()
        .map(|(i, z)| {
            let pos = ((i + 1) as f64 * hz / hz0 - 1.).clamp(0., (a.len() - 1) as f64);
            z - (a[pos.floor() as usize] * (1. - pos.fract())
                + a[pos.ceil() as usize] * pos.fract())
        })
        .collect();
    center(&mut d);
    d.iter().map(|x| x * x).sum::<f64>() / d.len() as f64
}
impl Search {
    pub fn save(&mut self, mags: &[f64], x: &[f64], pitch: u8, voicing: u8, ctx: &Context) {
        self.future.push_back(Preview {
            mags: mags.to_vec(),
            shape: x.to_vec(),
            pitch,
            voicing,
            ctx: ctx.clone(),
        });
    }
    pub fn select(&self, v: &mut Indices, h: &History, x: &[f64], mags: &[f64]) {
        let n = x.len();
        let error = |q| {
            expand(q, n)
                .iter()
                .zip(x)
                .map(|(a, b)| a - b)
                .collect::<Vector>()
        };
        let mut choices = vec![*v];
        // For each coarse split, retain the two alternatives that do least
        // damage at the present instant. Keep fine coefficients unchanged.
        for g in 0..2 {
            let idx = experimental::get(*v, g);
            let mut best = [(f64::INFINITY, *v); 2];
            for &i in &power::NEAR[g][idx] {
                if i == idx {
                    continue;
                }
                let mut q = *v;
                experimental::set(&mut q, g, i);
                let cost = loss(&error(q), mags);
                if cost < best[0].0 {
                    best[1] = best[0];
                    best[0] = (cost, q);
                } else if cost < best[1].0 {
                    best[1] = (cost, q);
                }
            }
            choices.extend(best.map(|(_, q)| q));
        }
        let base = loss(&error(*v), mags);
        let mut best = f64::INFINITY;
        for q in choices {
            let mut prior = error(q);
            let mut cost = loss(&prior, mags);
            if cost > base * 1.35 + 0.015 {
                continue;
            }
            let mut history = h.clone();
            history.update(q);
            let mut weight = 0.78;
            for next in &self.future {
                let last = history.hz;
                let future = next.advance(&mut history);
                cost += weight * loss(&future, &next.mags);
                if self.id >= 3 {
                    cost += weight * 0.65 * slope_error(&prior, last, &future, history.hz);
                }
                if cost >= best {
                    break;
                }
                prior = future;
                weight *= 0.78;
            }
            if cost < best {
                *v = q;
                best = cost;
            }
        }
    }
}

pub struct Sequence {
    scout: NextEncoder,
    live: NextEncoder,
    buffer: VecDeque<Samples>,
    extra: usize,
}
impl Sequence {
    pub fn new(id: u8) -> Option<Self> {
        if id > 6 {
            return None;
        }
        let make = || NextEncoder::vowel(if id >= 5 { 8 } else { 0 });
        let mut scout = make();
        scout.encoder.preview.capture = true;
        let mut live = make();
        live.encoder.preview.id = id;
        Some(Self {
            scout,
            live,
            buffer: VecDeque::new(),
            extra: match id {
                0 => 0,
                1 | 3 | 5 => 1,
                _ => 2,
            },
        })
    }
    pub fn push(&mut self, input: Samples) -> Option<Indices> {
        self.buffer.push_back(input);
        if self.extra != 0 && self.buffer.len() > 1 {
            let j = self.buffer.len() - 2;
            self.scout
                .encode79(&self.buffer[j], self.buffer.get(j + 1), 0);
        }
        if self.buffer.len() > self.extra + 1 {
            self.emit()
        } else {
            None
        }
    }
    fn emit(&mut self) -> Option<Indices> {
        let current = self.buffer.pop_front()?;
        if self.extra != 0 {
            let states = &mut self.scout.encoder.preview.future;
            states.pop_front()?;
            std::mem::swap(states, &mut self.live.encoder.preview.future);
        }
        let v = self.live.encode79(&current, self.buffer.front(), 0);
        if self.extra != 0 {
            std::mem::swap(
                &mut self.scout.encoder.preview.future,
                &mut self.live.encoder.preview.future,
            );
        }
        Some(v)
    }
    pub fn finish(mut self) -> Vec<Indices> {
        if self.extra != 0
            && let Some(last) = self.buffer.back()
        {
            self.scout.encode79(last, None, 0);
        }
        let mut tail = vec![];
        while let Some(v) = self.emit() {
            tail.push(v);
        }
        tail
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn samples() -> Vec<Samples> {
        let mut seed = 113u32;
        (0..32)
            .map(|i| {
                std::array::from_fn(|k| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed as i32 >> 19) as f64;
                    let t = (160 * i + k) as f64 / 8000.;
                    let phase = 2. * PI * (120. * t + 45. * t * t);
                    let voiced =
                        3000. * (phase.sin() + 0.5 * (2. * phase).sin() + 0.4 * (9. * phase).cos());
                    (match i % 16 {
                        0..=3 => noise,
                        4..=8 => voiced + noise * 0.5,
                        9..=14 => voiced,
                        _ => 0.,
                    }) as i16
                })
            })
            .collect()
    }
    #[test]
    fn replay_actual_shape() {
        let x = samples();
        for id in [0, 8] {
            let mut h = History::default();
            let mut e = NextEncoder::vowel(id);
            e.encoder.preview.capture = true;
            for (j, frame) in x.iter().enumerate() {
                e.encode79(frame, x.get(j + 1), 0);
                let p = e.encoder.preview.future.pop_front().unwrap();
                let residual = p.advance(&mut h);
                assert_eq!(h.log, e.encoder.history.log);
                assert_eq!(h.hz, e.encoder.history.hz);
                assert!(loss(&residual, &p.mags).is_finite());
            }
        }
    }
    #[test]
    fn delay_and_tail() {
        let x = samples();
        for id in 0..=6 {
            let mut seq = Sequence::new(id).unwrap();
            let mut emitted = vec![];
            let mut original = NextEncoder::vowel(if id >= 5 { 8 } else { 0 });
            for (j, frame) in x.iter().enumerate() {
                let v = seq.push(*frame);
                assert_eq!(v.is_some(), j > seq.extra);
                emitted.extend(v);
            }
            emitted.extend(seq.finish());
            assert_eq!(emitted.len(), x.len());
            let mut changes = 0;
            original.encoder.preview.capture = true;
            let mut state = History::default();
            let mut losses = [0.; 2];
            for (j, v) in emitted.into_iter().enumerate() {
                let base = original.encode79(&x[j], x.get(j + 1), 0);
                let p = original.encoder.preview.future.pop_front().unwrap();
                state.update(v);
                for (k, history) in [&original.encoder.history, &state].into_iter().enumerate() {
                    let error: Vector = history
                        .log
                        .iter()
                        .zip(&p.shape)
                        .map(|(a, b)| a - b)
                        .collect();
                    losses[k] += loss(&error, &p.mags);
                }
                assert_eq!((v.pitch, v.voicing), (base.pitch, base.voicing));
                assert!(v.protect().is_some());
                if v != base {
                    changes += 1;
                }
            }
            for v in &mut losses {
                *v = 6.0206 * (*v / x.len() as f64).sqrt();
                assert!(v.is_finite());
            }
            eprintln!(
                "id {id}, changed {changes} of {}, measured shape RMSE {losses:.3?} dB",
                x.len()
            );
            if id == 0 {
                assert_eq!(changes, 0);
            }
        }
    }
}
