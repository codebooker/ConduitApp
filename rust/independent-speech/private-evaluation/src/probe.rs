//! Controlled one-factor diagnostics. IDs are exclusive, not bitmasks.
use super::*;
pub const LABELS: [&str; 24] = [
    "baseline robust 12",
    "spectral prediction off",
    "spectral prediction coefficient 0.50",
    "spectral prediction coefficient 0.80",
    "predict by harmonic count ratio",
    "harmonic count at high pitch cell edge",
    "harmonic count at low pitch cell edge",
    "nearest harmonic count instead of floor",
    "force all voiced after encoding",
    "force all unvoiced after encoding",
    "unpitched grid 75 Hz",
    "unpitched grid 125 Hz",
    "gain predictor 0.45",
    "gain predictor 0.55",
    "attenuate unvoiced harmonics 3 dB",
    "boost unvoiced harmonics 3 dB",
    "replace HOC with nearest neutral vectors",
    "replace PRBA with nearest neutral vectors",
    "decrement transmitted pitch index only",
    "increment transmitted pitch index only",
    "equivalent voicing code alternate index",
    "attenuate spectral residual by 15 percent",
    "boost spectral residual by 15 percent",
    "remove local gain feedback and bias",
];
pub(super) fn grid(p: u8, mask: u8, id: u8) -> (f64, usize) {
    let (f, n) = mixed::grid(p, mask);
    let count = 0.4627 * 8000. / f;
    let edge = 2f64.powf(0.5 / 45.368);
    let count = match id {
        5 => (count / edge).floor(),
        6 => (count * edge).floor(),
        7 => count.round(),
        _ => return (f, n),
    };
    (f, (count as usize).clamp(10, 56))
}
pub(super) fn post(mut v: Indices, id: u8) -> Indices {
    match id {
        8 => v.voicing = 0,
        9 => v.voicing = 16,
        16 => v.hoc = std::array::from_fn(|j| nearest(2 + j, &[0.; 4]) as u8),
        17 => {
            v.prba13 = nearest(0, &[0.; 3]) as u16;
            v.prba47 = nearest(1, &[0.; 4]) as u8;
        }
        18 => v.pitch = v.pitch.saturating_sub(1),
        19 => v.pitch = (v.pitch + 1).min(119),
        20 => {
            v.voicing = (0..32)
                .rev()
                .find(|&j| PROFILE[0][j] == PROFILE[0][v.voicing as usize])
                .unwrap() as u8
        }
        _ => {}
    }
    v
}
pub(super) fn gain_rho(id: u8) -> f64 {
    match id {
        12 => 0.45,
        13 => 0.55,
        _ => 0.5,
    }
}
pub(super) fn rho(id: u8) -> f64 {
    match id {
        1 => 0.,
        2 => 0.50,
        3 => 0.80,
        _ => 0.65,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::next::NextEncoder;
    #[test]
    fn equivalent_indices() {
        let mut original = Decoder::with_limiter();
        let mut alternate = Decoder::with_limiter();
        let mut different = 0;
        for voicing in 0..32 {
            let v = Indices {
                pitch: 55,
                voicing,
                gain: 25,
                prba13: 3,
                prba47: 2,
                hoc: [3, 2, 1, 0],
            };
            let q = post(v, 20);
            different += usize::from(q != v);
            assert_eq!(
                PROFILE[0][v.voicing as usize],
                PROFILE[0][q.voicing as usize]
            );
            let a = Indices::recover(&v.protect().unwrap());
            let b = Indices::recover(&q.protect().unwrap());
            assert_eq!(original.decode_or_mute(a), alternate.decode_or_mute(b));
        }
        eprintln!("different indices but same rendering: {different}/32");
        assert!(different > 0);
    }
    #[test]
    fn counts() {
        for mode in 5..=7 {
            let mut diff = 0;
            for p in 0..120 {
                let (hz, n) = grid(p, 0, mode);
                let (f, m) = shape(p);
                assert_eq!(hz, f);
                assert!(n.abs_diff(m) <= 1);
                diff += usize::from(m != n);
            }
            eprintln!("count mode {mode}: {diff} of 120 codes have different partition lengths");
            assert!(diff > 0);
        }
    }
    #[test]
    fn isolation() {
        let mut seed = 441u32;
        let audio: Vec<Samples> = (0..10)
            .map(|i| {
                std::array::from_fn(|j| {
                    let t = (160 * i + j) as f64 / 8000.;
                    seed = seed.wrapping_mul(1664525).wrapping_add(1013904223);
                    let noise = (seed >> 16) as i16 / 20;
                    noise
                        + if i < 7 {
                            (5000. * (2. * PI * 144. * t).sin()) as i16
                        } else {
                            0
                        }
                })
            })
            .collect();
        let mut base = NextEncoder::robust(12);
        let frames: Vec<_> = audio
            .iter()
            .enumerate()
            .map(|(j, x)| base.encode79(x, audio.get(j + 1), 0))
            .collect();
        assert!(NextEncoder::diagnostic(24).is_none());
        for id in 0..24 {
            let mut e = NextEncoder::diagnostic(id).unwrap();
            for (i, x) in audio.iter().enumerate() {
                let q = e.encode79(x, audio.get(i + 1), 0);
                assert_eq!(Indices::recover(&q.protect().unwrap()), Some(q));
                let v = frames[i];
                match id {
                    0 | 8 | 9 | 16..=20 => assert_eq!(q, post(v, id)),
                    12 | 13 | 23 => assert_eq!(Indices { gain: v.gain, ..q }, v),
                    1..=7 | 14 | 15 | 21 | 22 => {
                        assert_eq!((q.pitch, q.voicing), (v.pitch, v.voicing))
                    }
                    _ => {}
                }
            }
        }
    }
}
