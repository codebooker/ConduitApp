use speech_private::p25::*;
use std::io::{self, Read, Write};
fn main() -> io::Result<()> {
    let mut src = Vec::new();
    io::stdin().read_to_end(&mut src)?;
    let mut out = io::stdout().lock();
    match std::env::args().nth(1).as_deref() {
        Some("e") if src.len() % 320 == 0 => {
            let mut enc = Encoder::default();
            for f in src.chunks_exact(320) {
                out.write_all(&enc.encode(&std::array::from_fn(|i| {
                    i16::from_le_bytes([f[i * 2], f[i * 2 + 1]])
                })))?;
            }
        }
        Some("d") if src.len() % 11 == 0 => {
            let mut dec = Decoder::default();
            for f in src.chunks_exact(11) {
                for s in dec
                    .decode(f.try_into().unwrap())
                    .ok_or(io::ErrorKind::InvalidData)?
                {
                    out.write_all(&s.to_le_bytes())?;
                }
            }
        }
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    }
    Ok(())
}
