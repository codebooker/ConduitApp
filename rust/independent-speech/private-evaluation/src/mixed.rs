//! Independent parameter convention trials. No wire format or default changes.
use super::*;
pub(super) fn grid(p: u8, mask: u8) -> (f64, usize) {
    if mask & 64 == 0 {
        return shape(p);
    }
    // Compare geometric cell center with the high frequency boundary.
    let hz = pitch_center(p).unwrap() * 2f64.powf(0.5 / 45.368);
    (hz, ((0.4627 * 8000. / hz).floor() as usize).clamp(10, 56))
}

pub(super) fn noise_scale(hz: f64, mask: u8) -> f64 {
    // An amplitude density integrated over one harmonic's bandwidth.
    match mask & 24 {
        8 => (hz / 150.).sqrt(),
        16 => (150. / hz).sqrt(),
        _ => 1.,
    }
}

pub(super) fn magnitudes(h: &History, v: Indices, mask: u8) -> Vector {
    let n = h.log.len();
    let mut z = h.log.clone();
    let original = z.iter().map(|x| (2. * x).exp2()).sum::<f64>();
    if mask & 129 != 0 {
        // Modify local contrast only; leave predictive state untouched.
        let amount = if mask & 1 != 0 { 0.26 } else { -0.30 };
        let radius = (350. / h.hz).round().max(1.) as usize;
        for (i, x) in z.iter_mut().enumerate() {
            let nearby = &h.log[i.saturating_sub(radius)..(i + radius + 1).min(n)];
            *x += amount * (*x - mean(nearby)).clamp(-1.5, 1.5);
        }
    }
    let total = z.iter().map(|x| (2. * x).exp2()).sum::<f64>();
    let mut scale = (original / total).sqrt();
    if mask & 32 != 0 {
        // Partially counteract the RMS gain that a peaky log envelope adds.
        scale *= (original / n as f64).powf(-0.17);
    }
    for (i, x) in z.iter_mut().enumerate() {
        *x = x.exp2() * scale;
        if !voiced(v.voicing as usize, (i + 1) as f64 * h.hz) {
            *x *= noise_scale(h.hz, mask);
        }
    }
    z
}

pub(super) fn spread(noise: &mut [f32; 40], f: f64, width: f64, a: f32) {
    let lo = f - width * 0.5;
    let hi = (f + width * 0.5).min(4000.);
    if hi <= lo {
        return;
    }
    for (i, b) in noise.iter_mut().enumerate() {
        let overlap = hi.min(100. * (i + 1) as f64) - lo.max(100. * i as f64);
        if overlap > 0. {
            *b = b.hypot(a * (overlap / (hi - lo)).sqrt() as f32);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;
    #[test]
    fn spectral_power() {
        for p in 0..120 {
            let (hz, n) = grid(p, 0);
            let (top, m) = grid(p, 64);
            assert!(top > hz && m <= n && m >= 10 && n <= 56);
            assert!((noise_scale(hz, 8) * noise_scale(hz, 16) - 1.).abs() < 1e-10);
            for j in 1..=n {
                let mut bands = [0.; 40];
                spread(&mut bands, hz * j as f64, hz, 1.);
                let power = bands.iter().map(|a| a * a).sum::<f32>();
                assert!((power - 1.).abs() < 1e-5);
            }
        }
    }
    #[test]
    fn transition_modes() {
        let audio: Vec<Samples> = (0..12)
            .map(|j| {
                std::array::from_fn(|i| {
                    let t = (j * 160 + i) as f64 / 8000.;
                    (6000. * (2. * PI * (100. + t * 90.) * t).sin()
                        + 2500. * (2. * PI * 365. * t).sin()) as i16
                })
            })
            .collect();
        let mut baseline = NextEncoder::default();
        let bits: Vec<_> = audio
            .iter()
            .enumerate()
            .map(|(i, x)| baseline.encode79(x, audio.get(i + 1), 0))
            .collect();
        for mask in [0, 1, 2, 4, 8, 16, 32, 64, 128, 255] {
            let mut encoder = NextEncoder::mixed(mask);
            let mut decoder = Decoder::mixed(mask);
            let mut original = Decoder::with_limiter();
            for (i, x) in audio.iter().enumerate() {
                let v = encoder.encode79(x, audio.get(i + 1), 0);
                assert_eq!(Indices::recover(&v.protect().unwrap()), Some(v));
                let y = decoder.decode_or_mute(Some(bits[i]));
                if mask == 0 {
                    assert_eq!(v, bits[i]);
                    assert_eq!(y, original.decode_or_mute(Some(bits[i])));
                }
                if mask == 1 || mask == 32 {
                    assert_eq!(
                        Indices {
                            gain: bits[i].gain,
                            ..v
                        },
                        bits[i]
                    );
                }
                if mask == 4 || mask == 128 {
                    assert_eq!(
                        Indices {
                            voicing: bits[i].voicing,
                            ..v
                        },
                        bits[i]
                    );
                }
                assert!(y.iter().all(|x| x.unsigned_abs() <= 32736));
                assert!(decoder.history.log.iter().all(|x| x.is_finite()));
            }
            for _ in 0..3 {
                assert_eq!(decoder.decode_or_mute(None), [0; 160]);
            }
            assert_eq!(
                decoder.decode_or_mute(Some(bits[0])),
                Decoder::mixed(mask).decode_or_mute(Some(bits[0]))
            );
        }
    }
}
