// Static fixed decimal units avoid text parsing and preserve the f64 values
// used by the current receiver. A row allocation happens once per process.
use super::Vector;
include!("measured/data.rs");

fn rows(data: &[i32], width: usize, unit: f64) -> impl Iterator<Item = Vector> + '_ {
    data.chunks_exact(width)
        .map(move |r| r.iter().map(|&v| f64::from(v) / unit).collect())
}

fn spectral(data: &[i32], unit: f64) -> impl Iterator<Item = Vector> + '_ {
    let (low, high) = data.split_at(512 * 3);
    rows(low, 3, unit).chain(rows(high, 4, unit))
}

pub(super) fn half() -> Vec<Vector> {
    rows(&BANDS[..32], 32, 1.0)
        .chain(rows(&GAIN, 32, 10000.0))
        .chain(rows(&BANDS[32..], 4, 1.0))
        .chain(spectral(&HALF, 1000000.0))
        .collect()
}
pub(super) fn star() -> Vec<Vector> {
    spectral(&STAR, 10000.0).collect()
}
