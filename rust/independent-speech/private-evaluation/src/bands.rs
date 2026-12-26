//! Experiments on the boundaries of the eight published voicing bands.

pub(super) fn index(id: u8, f: f64, hz: f64) -> usize {
    // Eq. 2 gives b_k < l <= b_{k+1}. Normalize f0 by 8000 Hz.
    let offset = match id {
        1 => 125.,
        2 => -125.,
        3 => 0.,
        4 => hz * 0.5,
        5 => -hz * 0.5,
        _ => return ((f / 500.).floor() as usize).min(7),
    };
    (((f + offset) / 500.).ceil() as usize)
        .saturating_sub(1)
        .min(7)
}

pub(super) fn allowed(id: u8, i: usize) -> bool {
    match id {
        6 => matches!(i, 0 | 2 | 4 | 8 | 9 | 10 | 12 | 14 | 16),
        7 => matches!(i, 0 | 4..=11 | 16),
        8 => matches!(i, 0 | 4 | 8..=10 | 16),
        9 => matches!(i, 0 | 16),
        _ => true,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::PROFILE;
    #[test]
    fn boundaries() {
        for hz in [57., 100., 125., 175., 250., 333.] {
            for l in 1..=56 {
                let f = l as f64 * hz;
                if f > 3875. {
                    break;
                }
                let b = index(1, f, hz) as f64;
                assert!(l as f64 > ((500. * b - 125.) / hz).floor());
                assert!(l as f64 <= ((500. * b + 375.) / hz).floor());
            }
        }
        assert_eq!(index(1, 375., 125.), 0);
        assert_eq!(index(1, 375.01, 125.), 1);
        assert_eq!(index(1, 4000., 125.), 7);
    }
    #[test]
    fn subsets() {
        for id in 6..=9 {
            for i in (0..32).filter(|&i| allowed(id, i)) {
                assert!(!PROFILE[0][..i].contains(&PROFILE[0][i]));
                let mask = PROFILE[0][i] as u8;
                if id != 7 {
                    assert_eq!(mask.leading_ones(), mask.count_ones());
                }
            }
        }
    }
}
