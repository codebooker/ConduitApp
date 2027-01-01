//! Bounded future envelope estimates from an independent Track 7 pass.
use super::*;
use next::NextEncoder;
use std::collections::VecDeque;

pub struct Horizon {
    scout: NextEncoder,
    live: NextEncoder,
    queue: VecDeque<Samples>,
    extra: usize,
    shift: u8,
    stagger: u8,
    #[cfg(feature = "pitch-trial-650")]
    scout_pitches: [Option<f64>; 5],
}
impl Horizon {
    pub fn margin(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::stagger(1)?;
        if id != 0 {
            h.stagger = id + 4;
        }
        Some(h)
    }
    pub fn period(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::adapt(1)?;
        if id != 0 {
            h.scout.encoder.joint = 7 + id;
            h.live.encoder.joint = 7 + id;
        }
        Some(h)
    }
    pub fn adapt(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::branch(3)?;
        h.scout.encoder.joint = 4 + id;
        h.live.encoder.joint = 4 + id;
        Some(h)
    }
    pub fn joint(id: u8) -> Option<Self> {
        if id > 4 {
            return None;
        }
        let mut h = Self::branch(3)?;
        h.scout.encoder.joint = id;
        h.live.encoder.joint = id;
        Some(h)
    }
    pub fn center(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::branch(3)?;
        h.scout.encoder.center_mode = id;
        h.live.encoder.center_mode = id;
        Some(h)
    }
    pub fn stagger(id: u8) -> Option<Self> {
        if id > 4 {
            return None;
        }
        let mut h = Self::branch(3)?;
        h.stagger = id;
        Some(h)
    }
    pub fn shift(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::beam(3)?;
        h.shift = id;
        Some(h)
    }
    pub fn branch(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::beam(1)?;
        if id != 0 {
            h.live.encoder.modulation.as_mut()?.beam = id + 3;
        }
        Some(h)
    }
    pub fn beam(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::blend(1)?;
        h.live.encoder.modulation.as_mut()?.beam = id;
        Some(h)
    }
    pub fn trust(id: u8) -> Option<Self> {
        if id > 4 {
            return None;
        }
        let mut h = Self::blend(1)?;
        h.live.encoder.modulation.as_mut()?.trust = id;
        Some(h)
    }
    pub fn blend(id: u8) -> Option<Self> {
        let mut h = Self::outlook(2)?;
        h.live.encoder.modulation.as_mut()?.outlook3_share = match id {
            0 => 0.,
            1 => 0.30,
            2 => 0.10,
            _ => return None,
        };
        Some(h)
    }
    pub fn outlook(id: u8) -> Option<Self> {
        if id > 3 {
            return None;
        }
        let mut h = Self::new(4)?;
        if id > 0 {
            let m = h.live.encoder.modulation.as_mut()?;
            m.mid = 4;
            m.anchor = 2;
            m.upper_mode = if id == 3 { 3 } else { 2 };
            h.scout.encoder.modulation.as_mut()?.capture_mid = id >= 2;
        }
        Some(h)
    }
    pub fn anchor(id: u8) -> Option<Self> {
        if id > 5 {
            return None;
        }
        let mut h = Self::new(if id == 5 { 4 } else { 0 })?;
        let m = h.live.encoder.modulation.as_mut()?;
        m.mid = 4;
        m.anchor = if id == 5 { 0 } else { id };
        Some(h)
    }
    pub fn new(id: u8) -> Option<Self> {
        let extra = match id {
            0 => 0,
            1 | 3 => 1,
            2 | 4 => 2,
            _ => return None,
        };
        let mut live = NextEncoder::track(7);
        live.encoder.modulation.as_mut()?.horizon = id;
        Some(Self {
            scout: NextEncoder::track(7),
            live,
            queue: VecDeque::new(),
            extra,
            shift: 0,
            stagger: 0,
            #[cfg(feature = "pitch-trial-650")]
            scout_pitches: [None; 5],
        })
    }
    pub fn push(&mut self, s: Samples) -> Option<Indices> {
        self.queue.push_back(s);
        let n = self.queue.len();
        if self.extra != 0 && n >= 2 {
            let _word = self.scout.encode79(&self.queue[n - 2], self.queue.back(), 0);
            #[cfg(feature = "pitch-trial-650")]
            if self.live.encoder.joint == 9 && self.extra == 2 {
                // The existing scout is two frames ahead of the live encoder.
                // Keep unvoiced slots so the middle stays aligned with now.
                self.scout_pitches.rotate_left(1);
                self.scout_pitches[4] = pitch_center(_word.pitch)
                    .filter(|_| voiced(_word.voicing as usize, 250.));
            }
        }
        if n >= self.extra + 2 {
            self.emit()
        } else {
            None
        }
    }
    fn emit(&mut self) -> Option<Indices> {
        let now = self.queue.pop_front()?;
        if self.live.encoder.joint != 0 {
            self.live
                .encoder
                .measured
                .clone_from(&self.scout.encoder.measured);
        }
        if self.extra != 0 {
            let future = &mut self.live.encoder.modulation.as_mut().unwrap().future;
            future.clear();
            let past = &self.scout.encoder.modulation.as_ref().unwrap().past;
            let count = self.extra.min(self.queue.len());
            future.extend(past.iter().skip(past.len() - count).copied());
            let scout = self.scout.encoder.modulation.as_ref().unwrap();
            let live = self.live.encoder.modulation.as_mut().unwrap();
            if live.trust != 0 {
                live.check_forecasts(scout, count);
            }
            if scout.capture_mid {
                let dst = &mut self.live.encoder.modulation.as_mut().unwrap().mid_future;
                dst.clear();
                dst.extend(
                    scout
                        .mid_history
                        .iter()
                        .skip(scout.mid_history.len() - count)
                        .copied(),
                );
            }
        }
        let id = self.live.encoder.modulation.as_ref()?.beam;
        if id == 0 || self.queue.is_empty() {
            return Some(self.live.encode79(&now, self.queue.front(), 0));
        }
        #[cfg(feature = "pitch-trial-650")]
        if self.live.encoder.joint == 9 && self.extra == 2 && self.queue.len() == 3 {
            self.live.adjacent = Some(self.scout_pitches);
        }
        let branch = self.live.fork_blend();
        let winner = self.live.encode79(&now, self.queue.front(), 0);
        let Some((q, gap)) = self.live.encoder.modulation.as_ref()?.runner else {
            return Some(winner);
        };
        if gap > if id == 3 { 0.004 } else { 0.011 } {
            return Some(winner);
        }
        #[cfg(test)]
        {
            let mut replay = branch.fork_blend();
            assert_eq!(replay.encode79(&now, self.queue.front(), 0), winner);
            assert_eq!(replay.encoder.history.log, self.live.encoder.history.log);
            assert_eq!(replay.encoder.history.g, self.live.encoder.history.g);
        }
        let third = self.live.encoder.modulation.as_ref()?.third;
        let depth = if id >= 5 { 2.min(self.queue.len()) } else { 1 };
        let rollout = |current: &NextEncoder| {
            let mut forecast = current.fork_blend();
            let mut powers = [[0.; 17]; 4];
            if self.stagger != 0 {
                powers[0] = branch.encoder.modulation.as_ref().unwrap().powers();
                powers[1] = current.encoder.modulation.as_ref().unwrap().powers();
            }
            let mut costs = [(0., 0., 0.); 2];
            for (k, cost) in costs.iter_mut().enumerate().take(depth) {
                let m = forecast.encoder.modulation.as_mut().unwrap();
                m.beam = 0;
                m.future.pop_front();
                m.mid_future.pop_front();
                forecast.encode79(&self.queue[k], self.queue.get(k + 1), 0);
                *cost = forecast.encoder.modulation.as_ref().unwrap().path_loss();
                if self.stagger != 0 {
                    powers[k + 2] = forecast.encoder.modulation.as_ref().unwrap().powers();
                }
            }
            let power = if self.shift != 0 {
                Some(forecast.encoder.modulation.as_ref().unwrap().powers())
            } else {
                None
            };
            (costs, power, powers)
        };
        let (control, base_power, baseline) = rollout(&self.live);
        let (target, discount, limit) = match id {
            1 | 4 | 5 => (0.35, 0.24, 0.025),
            2 | 6 => (0.65, 0.36, 0.025),
            _ => (0.5, 0.20, 0.),
        };
        let mut selected = winner;
        let mut excess = 0.;
        for (candidate, loss) in [Some((q, gap)), third].into_iter().flatten() {
            if loss > 0.011 {
                continue;
            }
            let mut path = branch.fork_blend();
            path.encoder.modulation.as_mut()?.force = Some(candidate);
            let runner = path.encode79(&now, self.queue.front(), 0);
            #[cfg(test)]
            {
                assert_eq!(
                    Indices {
                        gain: candidate.gain,
                        ..runner
                    },
                    candidate
                );
                assert_ne!(runner, winner);
                assert_eq!(
                    (runner.pitch, runner.voicing),
                    (winner.pitch, winner.voicing)
                );
            }
            let (forecast, trial_power, alternative) = rollout(&path);
            let mut benefit = 0.;
            let mut eligible = true;
            for k in 0..depth {
                let (a, b, c) = control[k];
                let (x, y, z) = forecast[k];
                eligible &= z <= c + limit && (id != 3 || (x < a && y < b));
                let step = (1. - target) * (a - x) + target * (b - y);
                benefit += if k == 0 { step } else { 0.58 * step };
            }
            if eligible && self.stagger != 0 && depth == 2 {
                let pcm = [
                    branch.encoder.previous.as_ref().unwrap(),
                    &now,
                    &self.queue[0],
                    &self.queue[1],
                ];
                benefit = modulation::stagger(
                    self.stagger,
                    pcm,
                    baseline,
                    alternative,
                    benefit,
                    (loss + 0.0004 + excess) / discount,
                );
            }
            if eligible && discount * benefit > loss + 0.0004 + excess {
                if self.shift != 0 {
                    let raw = [branch.encoder.previous.as_ref()?, &now, self.queue.front()?];
                    let prev = branch.encoder.modulation.as_ref()?.powers();
                    let base = [
                        prev,
                        self.live.encoder.modulation.as_ref()?.powers(),
                        base_power?,
                    ];
                    let trial = [
                        prev,
                        path.encoder.modulation.as_ref()?.powers(),
                        trial_power?,
                    ];
                    if !modulation::accept_shift(self.shift, raw, base, trial) {
                        continue;
                    }
                }
                excess = discount * benefit - (loss + 0.0004);
                selected = runner;
                self.live = path;
            }
        }
        Some(selected)
    }
    pub fn finish(mut self) -> Vec<Indices> {
        if self.extra != 0
            && let Some(last) = self.queue.back()
        {
            self.scout.encode79(last, None, 0);
        }
        std::iter::from_fn(|| self.emit()).collect()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn blend_endpoints() {
        let mut seed = 57u32;
        let frames: Vec<Samples> = (0..120)
            .map(|k| {
                std::array::from_fn(|i| {
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed as i32 >> 21) as f64;
                    let t = (160 * k + i) as f64 / 8000.;
                    let a = 2. * PI * (140. * t + 3. * (7. * t).cos());
                    let gain = if k % 8 < 3 { 340. } else { 3600. };
                    (gain * (a.sin() + 0.4 * (5. * a).sin() + 0.7 * (8. * a).cos()) + noise) as i16
                })
            })
            .collect();
        let run = |mut h: Horizon| {
            let mut out = vec![];
            for (i, &x) in frames.iter().enumerate() {
                out.extend(h.push(x));
                assert_eq!(out.len(), i.saturating_sub(2));
            }
            out.extend(h.finish());
            assert_eq!(out.len(), frames.len());
            out
        };
        let a = run(Horizon::outlook(2).unwrap());
        let b = run(Horizon::outlook(3).unwrap());
        let mut full = Horizon::blend(0).unwrap();
        full.live
            .encoder
            .modulation
            .as_mut()
            .unwrap()
            .outlook3_share = 1.;
        assert_eq!(a, run(Horizon::blend(0).unwrap()));
        assert_eq!(b, run(full));
        for id in 1..=2 {
            let trial = run(Horizon::blend(id).unwrap());
            let mut changed = 0;
            for (v, q) in trial.iter().zip(&a) {
                assert_eq!((v.pitch, v.voicing), (q.pitch, q.voicing));
                assert!(v.protect().is_some());
                changed += usize::from(v != q);
            }
            eprintln!("blend {id} changed {changed}/120");
        }
    }
    #[test]
    fn horizon_delay() {
        let data: Vec<Samples> = (0..100)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    let p = 2. * PI * (145. * t + 4. * (t * 8.).sin());
                    ((2400. + 1800. * (t * 21.).sin())
                        * (p.sin() + 0.8 * (3. * p).sin() + 0.6 * (8. * p).cos()))
                        as i16
                })
            })
            .collect();
        let mut base = NextEncoder::track(7);
        let control: Vec<_> = data
            .iter()
            .enumerate()
            .map(|(j, s)| base.encode79(s, data.get(j + 1), 0))
            .collect();
        for id in 0..=4 {
            let mut h = Horizon::new(id).unwrap();
            let mut y = vec![];
            for (j, s) in data.iter().enumerate() {
                y.extend(h.push(*s));
                assert_eq!(y.len(), j.saturating_sub(h.extra));
                if !y.is_empty() && h.extra != 0 {
                    let live = h.live.encoder.modulation.as_ref().unwrap();
                    let scout = h.scout.encoder.modulation.as_ref().unwrap();
                    assert_eq!(live.future.len(), h.extra);
                    assert_eq!(live.future.back(), scout.past.back());
                    assert_eq!(
                        live.past.back().unwrap().0,
                        scout.past[scout.past.len() - 1 - h.extra].0
                    );
                }
            }
            y.extend(h.finish());
            assert_eq!(y.len(), data.len());
            if id == 0 {
                assert_eq!(y, control);
            }
            let mut changes = 0;
            for (v, b) in y.iter().zip(&control) {
                assert_eq!((v.pitch, v.voicing), (b.pitch, b.voicing));
                assert!(v.protect().is_some());
                changes += usize::from(v != b);
            }
            eprintln!("horizon {id} changes {changes}");
        }
    }
}
