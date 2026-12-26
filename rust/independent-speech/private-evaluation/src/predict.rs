//! Private spectral prediction controls. Decoder state uses the original rho.
use super::*;

pub(super) fn rms(x: &[f64]) -> f64 {
    (x.iter().map(|v| (2. * v).exp2()).sum::<f64>() / (2. * x.len() as f64)).sqrt()
}
pub(super) fn normalization(input: f64, output: f64) -> f64 {
    // Existing gain feedback covers 22% of the level correction in range.
    // Limit the additional term to protect against isolated large peaks.
    0.78 * (input / output).log2().clamp(-0.75, 0.75)
}
pub(super) fn adjust(id: u8, x: &mut [f64], hz: f64, history: &History, slow: &mut History) {
    let n = x.len();
    let p = history.prediction_mode(hz, n, 0);
    let width = match id {
        10 => 440. / 260.,
        11 => 440. / 750.,
        _ => 1.,
    };
    let mut broad = motion::smooth(&p, hz * width);
    let alpha = match id {
        1 => 0.05,
        2 => 0.10,
        4 => 0.20,
        5 => 0.25,
        6 => 0.30,
        _ => 0.15,
    };
    let detail = match id {
        7 => -0.15,
        8 => 0.075,
        9 => 0.15,
        _ => 0.,
    };
    match id {
        12 => {
            // Persistent broad component in physical frequency, keeping
            // the normal one-frame predictor as a separate reference.
            if !slow.log.is_empty() {
                let prior = slow.prediction_mode(hz, n, 0);
                for (v, old) in broad.iter_mut().zip(prior) {
                    *v = 0.60 * *v + 0.40 * old / 0.65;
                }
            }
            if !history.log.is_empty() {
                slow.hz = hz;
                slow.log = broad.clone();
            }
        }
        13 => {
            let now = motion::smooth(x, hz);
            for (b, t) in broad.iter_mut().zip(now) {
                let d = t - *b / 0.65;
                *b *= 1. / (1. + 0.60 * d * d);
            }
        }
        14 | 15 => {
            let mut low = dct(&p);
            low[if id == 14 { 4 } else { 2 }..].fill(0.);
            broad = inverse(&low);
        }
        _ => {}
    }
    for (i, v) in x.iter_mut().enumerate() {
        *v -= alpha * broad[i] + detail * (p[i] - broad[i]);
    }
    center(x);
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;

    #[test]
    fn split_recombines() {
        let mut slow = History::default();
        let mut history = History {
            hz: 137.,
            log: (0..27).map(|i| (i as f64 * 0.72).cos()).collect(),
            ..Default::default()
        };
        center(&mut history.log);
        for pitch in 0..120 {
            let (hz, n) = shape(pitch);
            let mut x = vec![0.; n];
            adjust(9, &mut x, hz, &history, &mut slow);
            let pred = history.prediction_mode(hz, n, 0);
            for (a, b) in x.iter().zip(pred) {
                assert!((a + 0.15 * b).abs() < 1e-10);
            }
        }
    }
    #[test]
    fn calibration_limits() {
        assert_eq!(normalization(2., 2.), 0.);
        assert!(normalization(10., 0.1) < 0.59);
        assert!(normalization(0.1, 10.) > -0.59);
        for step in -12..=12 {
            let delta = step as f64 / 16.;
            let remaining = delta - 0.22 * delta - normalization(delta.exp2(), 1.);
            assert!(remaining.abs() < 1e-12);
        }
    }
    #[test]
    fn independent_gain() {
        let frames: Vec<Samples> = (0..35)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (160 * j + i) as f64 / 8000.;
                    let phase = 2. * PI * (125. * t + 12. * t * t);
                    let env = |k: f64| {
                        0.04 + (-((k - 4. - 2. * (17. * t).sin()) / 1.5).powi(2)).exp()
                            + 0.45 * (-((k - 14. - 4. * (11. * t).cos()) / 2.).powi(2)).exp()
                    };
                    let level = if j % 15 < 5 { 700. } else { 3600. };
                    (level
                        * (1..=24)
                            .map(|k| {
                                env(k as f64) * (phase * k as f64 + 0.31 * (k * k) as f64).sin()
                            })
                            .sum::<f64>()) as i16
                })
            })
            .collect();
        let mut errors = [0.; 2];
        for id in 0..16 {
            let mut a = NextEncoder::predict(id);
            let mut b = NextEncoder::predict(id + 16);
            let mut old = NextEncoder::motion(12);
            let mut histories = [History::default(), History::default()];
            for (j, frame) in frames.iter().enumerate() {
                let next = frames.get(j + 1);
                let x = a.encode79(frame, next, 0);
                let y = b.encode79(frame, next, 0);
                assert_eq!(Indices { gain: y.gain, ..x }, y);
                if id == 3 {
                    assert_eq!(x, old.encode79(frame, next, 0));
                }
                let target =
                    (frame.iter().map(|&v| f64::from(v).powi(2)).sum::<f64>() / 160.).sqrt();
                for (i, (h, v)) in histories.iter_mut().zip([x, y]).enumerate() {
                    h.update(v);
                    if j >= 3 {
                        let estimate = h.g.exp2() * rms(&h.log);
                        errors[i] += (20. * (estimate / target).log10()).powi(2);
                    }
                }
            }
        }
        for value in &mut errors {
            *value = (*value / 512.).sqrt();
        }
        eprintln!("Frame RMS deviation without/with shape compensation {errors:?} dB");
        assert!(errors[1] < errors[0]);
    }
}
