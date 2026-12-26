//! Private voicing equivalence and bit-position diagnostics.
use super::*;

pub const MAX_ID: u8 = 30;
pub fn description(id: u8) -> String {
    match id {
        0 => "nominal Table 2".into(),
        1..=4 => {
            let a = [0, 2, 12, 14][id as usize - 1];
            format!("exchange {a} and {}", a + 1)
        }
        5..=19 => format!("exchange 16 and {}", id + 12),
        20 => "last equivalent index (probe 20)".into(),
        21 => "first equivalent index".into(),
        22 => "exchange all four voiced pairs".into(),
        23 => "toggle LSB when equivalent".into(),
        24 => "swap voicing and gain LSBs".into(),
        25 => "swap voicing and pitch LSBs".into(),
        26 => "swap voicing LSB and pitch third-lowest bit".into(),
        27 => "swap voicing and PRBA13 LSBs".into(),
        28 => "swap voicing LSB and HOC3 MSB".into(),
        29 => "zero voicing LSB only when equivalent".into(),
        30 => "all unvoiced indices except 16 map to 16".into(),
        _ => "invalid".into(),
    }
}

pub fn transform(mut v: Indices, id: u8) -> Indices {
    if v.bits().is_none() {
        return v;
    }
    let index = v.voicing as usize;
    let masks = &PROFILE[0];
    let exchange = |a: usize, b: usize| {
        if index == a {
            b
        } else if index == b {
            a
        } else {
            index
        }
    };
    match id {
        1..=4 => {
            let a = [0, 2, 12, 14][id as usize - 1];
            v.voicing = exchange(a, a + 1) as u8;
        }
        5..=19 => v.voicing = exchange(16, id as usize + 12) as u8,
        20 | 21 => {
            let all = || (0..32).filter(|&j| masks[j] == masks[index]);
            v.voicing = if id == 20 {
                all().next_back()
            } else {
                all().next()
            }
            .unwrap() as u8;
        }
        22 if index < 16 && masks[index ^ 1] == masks[index] => v.voicing ^= 1,
        23 if masks[index ^ 1] == masks[index] => v.voicing ^= 1,
        24..=28 => {
            let mut bits = v.bits().unwrap();
            bits.swap(35, [36, 39, 37, 40, 34][id as usize - 24]);
            v = Indices::from_bits(&bits).unwrap();
        }
        29 if masks[index ^ 1] == masks[index] => v.voicing &= !1,
        30 if index > 16 => v.voicing = 16,
        _ => {}
    }
    v
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample(index: u8) -> Indices {
        Indices {
            voicing: index,
            pitch: 70,
            gain: 25,
            prba13: 103,
            prba47: 11,
            hoc: [1, 2, 3, 4],
        }
    }
    #[test]
    fn exhaustive_indices() {
        for id in 0..=MAX_ID {
            for i in 0..32 {
                let a = sample(i);
                let b = transform(a, id);
                assert_eq!(Indices::recover(&b.protect().unwrap()), Some(b));
                if matches!(id, 20 | 21 | 29 | 30) {
                    assert_eq!(transform(b, id), b);
                } else {
                    assert_eq!(transform(b, id), a);
                }
                if !(24..=28).contains(&id) {
                    assert_eq!(
                        PROFILE[0][a.voicing as usize],
                        PROFILE[0][b.voicing as usize]
                    );
                    assert_eq!(
                        Indices {
                            voicing: a.voicing,
                            ..b
                        },
                        a
                    );
                }
                if id == 20 {
                    assert_eq!(b, probe::post(a, 20));
                }
            }
        }
    }
    #[test]
    fn physical_position() {
        let layout = independent_speech::channel::Layout::rectangle(4, 18).unwrap();
        for (id, index) in [(1, 0), (2, 2), (3, 12), (4, 14), (5, 16)] {
            let a = sample(index);
            let b = transform(a, id);
            let payload = a.bits().unwrap();
            let changed = b.bits().unwrap();
            assert_eq!(
                payload
                    .iter()
                    .zip(changed)
                    .enumerate()
                    .filter_map(|(i, (&v, w))| (v != w).then_some(i))
                    .collect::<Vec<_>>(),
                [35]
            );
            let p = layout.transpose(&a.protect().unwrap());
            let q = layout.transpose(&b.protect().unwrap());
            assert_eq!(
                std::array::from_fn::<_, 9, _>(|i| p[i] ^ q[i]),
                [0, 0, 16, 0, 0, 0, 0, 0, 0]
            );
        }
    }
    #[test]
    fn split_probe() {
        for i in 0..32 {
            let a = sample(i);
            let first = transform(a, 21);
            assert_eq!(transform(transform(first, 22), 19), transform(first, 20));
        }
    }
}
