//! Adjust only transmitted gain after all Track 7 state updates.
use super::*;
use next::NextEncoder;

pub struct Level {
    base: NextEncoder,
    id: u8,
    last: Option<([f64; 2], [f64; 2], f64)>,
    tail: [i16; 40],
    delta: f64,
}

fn power(s: &Samples) -> f64 {
    let dc = s.iter().map(|&v| v as f64).sum::<f64>() / 160.;
    s.iter().map(|&v| (v as f64 - dc).powi(2)).sum::<f64>() / 160.
}
fn db2(v: f64) -> f64 {
    0.5 * (v + 256.).log2()
}
impl Level {
    pub fn new(id: u8) -> Self {
        Self {
            base: NextEncoder::track(7),
            id,
            last: None,
            tail: [0; 40],
            delta: 0.,
        }
    }
    pub fn encode(&mut self, s: &Samples, next: Option<&Samples>) -> Indices {
        let mut v = self.base.encode79(s, next, 0);
        let history = &self.base.encoder.history;
        let baseline = (2. * history.g).exp2() * predict::rms(&history.log).powi(2);
        let mut shifted = [0; 160];
        shifted[..40].copy_from_slice(&self.tail);
        shifted[40..].copy_from_slice(&s[..120]);
        self.tail.copy_from_slice(&s[120..]);
        let input = [db2(power(s)), db2(power(&shifted))];
        let before = self.last.map_or(baseline, |(_, _, p)| p);
        let at = |shift: f64| {
            let p = baseline * (2. * shift).exp2();
            ([db2(p), db2(0.25 * before + 0.75 * p)], p)
        };
        let mut selected = self.delta * 0.5;
        if let Some((a, b, _)) = self.last {
            let step = input[0] - a[0];
            let edge = step.abs() > 0.52;
            let code = v.gain as usize;
            let cost = |shift: f64| {
                let (out, _) = at(shift);
                let error = |i: usize| {
                    let err = ((out[i] - b[i]) - (input[i] - a[i])).abs();
                    if matches!(self.id, 2 | 4) && err > 0.7 {
                        1.4 * err - 0.49
                    } else {
                        err.min(0.7).powi(2)
                    }
                };
                let penalty = shift.powi(2);
                match self.id {
                    1 => error(0) + 2.8 * penalty,
                    2 => error(0) + 1.4 * penalty,
                    3 => 0.5 * (error(0) + error(1)) + 1.9 * penalty,
                    _ => 0.25 * error(0) + 0.75 * error(1) + 1.25 * penalty,
                }
            };
            let mut best = cost(selected);
            let eligible = match self.id {
                1 | 3 => true,
                2 => edge,
                4 => edge || (input[1] - a[1]).abs() > 0.52,
                _ => false,
            };
            if eligible && input[0].min(a[0]) > 5. {
                for i in code.saturating_sub(1)..=(code + 1).min(31) {
                    if i == code {
                        continue;
                    }
                    let trial = self.delta * 0.5 + (PROFILE[1][i] - PROFILE[1][code]);
                    if trial.abs() > 0.24 {
                        continue;
                    }
                    let loss = cost(trial) + 0.003;
                    if loss < best {
                        selected = trial;
                        best = loss;
                        v.gain = i as u8;
                    }
                }
            }
        }
        self.delta = selected;
        let (output, p) = at(selected);
        self.last = Some((input, output, p));
        v
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn level_offsets() {
        let mut x = vec![];
        for i in 0..=160 * 80 {
            let t = i as f64 / 8000.;
            let k = [0.45, 1., 0.35, 0.15, 0.9, 0.2, 0.8, 0.12][(i / 477) % 8];
            let a = 2. * PI * (147. * t + 3. * (5. * t).sin());
            x.push((8200. * k * (a.sin() + 0.41 * (3. * a).sin() + 0.1 * (7. * a).sin())) as i16);
        }
        for offset in [0, 40, 80, 120] {
            let frames = x[offset..].as_chunks::<160>().0;
            let mut tx: [Level; 5] = std::array::from_fn(|i| Level::new(i as u8));
            let mut residual = [0.; 5];
            let mut loss = [0.; 5];
            let mut changed = [0; 5];
            let mut prior = [0.; 5];
            for (j, s) in frames.iter().enumerate() {
                let values = tx.each_mut().map(|e| e.encode(s, frames.get(j + 1)));
                for (i, v) in values.iter().enumerate() {
                    assert_eq!(
                        *v,
                        Indices {
                            gain: v.gain,
                            ..values[0]
                        }
                    );
                    assert!(v.gain.abs_diff(values[0].gain) <= 1);
                    changed[i] += usize::from(v.gain != values[0].gain);
                    assert!(tx[i].delta.abs() <= 0.24);
                    residual[i] = 0.5 * residual[i] + PROFILE[1][v.gain as usize]
                        - PROFILE[1][values[0].gain as usize];
                    assert!((residual[i] - tx[i].delta).abs() < 1e-10);
                    let (a, b, _) = tx[i].last.unwrap();
                    let d = b[0] - a[0];
                    if j > 4 {
                        loss[i] += (d - prior[i]).powi(2);
                    }
                    prior[i] = d;
                }
            }
            eprintln!(
                "offset {offset}, changes {changed:?}, contour RMS dB {:?}",
                loss.map(|v| 6.0206 * (v / (frames.len() - 5) as f64).sqrt())
            );
            assert!(loss[1] <= loss[0]);
        }
    }
}
