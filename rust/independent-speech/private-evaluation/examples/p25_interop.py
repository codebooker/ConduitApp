"""Cross-check Rust and a separate full-rate codec probe on 8 kHz mono s16le clips.

Both probes must accept e (encode) or d (decode) and use stdin/stdout.
Run each clip in a new process to reset both sides at talker boundaries.
"""
import argparse
import array
import math
import subprocess
import sys
from pathlib import Path


def probe(exe, mode, data):
    return subprocess.run([str(exe.resolve()), mode], input=data,
                          stdout=subprocess.PIPE, check=True).stdout


def check(path, codecs, receivers=()):
    pcm = path.read_bytes()
    if len(pcm) < 320 or len(pcm) % 320:
        raise ValueError(f"{path} must contain whole 160-sample speech frames")
    for tx in codecs:
        bits = probe(tx, "e", pcm)
        if len(bits) != 11 * (len(pcm) // 320) or any(x >= 208 for x in bits[::11]):
            raise ValueError(f"{tx} produced invalid speech payloads for {path}")
        for rx in [*codecs, *receivers]:
            data = probe(rx, "d", bits)
            if len(data) != len(pcm) or not any(data):
                raise ValueError(f"{tx} to {rx} failed on {path}")
            samples = array.array("h", data)
            if sys.byteorder != "little":
                samples.byteswap()
            rms = math.sqrt(sum(x*x for x in samples) / len(samples))
            print(f"{path.name}  {tx.name} -> {rx.name}  {len(bits)//11} frames  "
                  f"{20*math.log10(rms/32768):.1f} dBFS  peak {max(map(abs, samples))}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("rust", type=Path)
    parser.add_argument("reference", type=Path)
    parser.add_argument("clips", type=Path, nargs="+")
    parser.add_argument("--decoder", type=Path, action="append", default=[])
    args = parser.parse_args()
    for clip in args.clips:
        check(clip, [args.rust, args.reference], args.decoder)
