//! Offline 20 ms deadline check. Reads pre-encoded P25 words from stdin.
//! No capture, playback, app storage or network access.
#[cfg(feature = "p25-rust")]
fn main() {
    use conduit_mobile_voice::{
        p25::{Decoder, Encoder},
        p25_audio::Speaker,
    };
    use std::{hint::black_box, io::Read, time::Instant};
    let mut data = Vec::new();
    std::io::stdin().read_to_end(&mut data).unwrap();
    assert!(!data.is_empty() && data.len() % 11 == 0);
    for mode in 0..3 {
        let mut times = Vec::with_capacity(6000);
        let mut rx = Decoder::default();
        let mut tx = Encoder::default();
        let mut filter = Speaker::default();
        for word in data.chunks_exact(11).cycle().take(6000) {
            let start = Instant::now();
            let pcm = black_box(rx.decode(word.try_into().unwrap()).unwrap_or([0; 160]));
            if mode == 1 {
                for x in pcm.chunks_exact(80) {
                    black_box(filter.hop(x));
                }
            }
            if mode == 2 {
                black_box(tx.encode(&pcm));
            }
            times.push(start.elapsed().as_micros() as u64);
        }
        times.sort_unstable();
        println!(
            "{} us/frame mean={} p95={} p99={} max={} over20ms={}",
            ["RX", "RX+NR", "RX+TX"][mode],
            times.iter().sum::<u64>() / 6000,
            times[5700],
            times[5940],
            times[5999],
            times.iter().filter(|v| **v >= 20000).count()
        );
    }
}
#[cfg(not(feature = "p25-rust"))]
fn main() {
    panic!("Enable p25-rust")
}
