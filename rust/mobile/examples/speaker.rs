use conduit_mobile_voice::p25_audio::Speaker;
use std::io::{Read, Write};
fn main() {
    let mut src = vec![];
    std::io::stdin().read_to_end(&mut src).unwrap();
    let mut f = Speaker::default();
    let mut data = src
        .chunks_exact(2)
        .map(|b| i16::from_le_bytes([b[0], b[1]]))
        .collect::<Vec<_>>();
    data.resize(data.len().next_multiple_of(80) + 80, 0);
    let start = std::time::Instant::now();
    let result = data
        .chunks_exact(80)
        .flat_map(|x| f.hop(x))
        .skip(80)
        .flat_map(i16::to_le_bytes)
        .collect::<Vec<_>>();
    eprintln!(
        "{} us/frame",
        start.elapsed().as_micros() as f64 * 160. / data.len() as f64
    );
    std::io::stdout().write_all(&result[..src.len()]).unwrap();
}
