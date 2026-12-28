// Offline P25 encoder and decoder regression. Run tests/p25-pitch.sh.
#include "P25Wire.h"
#include <cmath>
#include <cstdio>
#include <initializer_list>

static bool check(int hz, double level, bool vowel = false) {
    const bool quiet = level < .025;
    int wrongPitch = 0;
    double phase = 0;
    imbe_vocoder_impl tx, rx;
    int16_t output[6400];
    for (int frame = 0; frame < 40; ++frame) {
        int16_t samples[160];
        uint8_t bits[11];
        for (int i = 0; i < 160; ++i) {
            const double angle = (frame * 160 + i) * hz * std::acos(-1.) / 4000;
            double x = 0;
            if (vowel) {
                // Weak fundamental and two resonant bands. An octave error
                // can still give low waveform error, so check pitch too.
                phase += std::acos(-1.) * hz / 4000;
                for (int h = 1; h <= 10; ++h) {
                    const double a = (hz*h - 620.) / 175;
                    const double b = (hz*h - 1300.) / 170;
                    x += std::sin(phase*h + .32*h*h) *
                         (.12/h + std::exp(-a*a) + .38*std::exp(-b*b));
                }
            } else {
                for (int h = 1; h <= 7; ++h) x += std::sin(h * angle) / h;
            }
            samples[i] = int16_t(std::round(level * x * 32767 / 1.8));
        }
        p25wire::compress(tx,samples, bits);
        if (vowel && !quiet && frame >= 10 &&
            std::abs(16000. / tx.measured_pitch() / hz - 1) > .12) ++wrongPitch;
        p25wire::expand(rx,output + frame * 160, bits);
    }
    const int period = int(std::round(8000. / hz));
    double error = 0, energy = 0;
    for (int i = 1600; i < 6400; ++i) {
        const double x = output[i], y = output[i-period];
        error += (x-y)*(x-y);
        energy += x*x + y*y;
    }
    std::printf("%d Hz level %.2f normalized error %.4f\n", hz, level, error/energy);
    if (wrongPitch) std::printf("%d Hz wrong pitch in %d steady frames\n", hz, wrongPitch);
    return wrongPitch == 0 && energy > 0 && error < (quiet ? .08 : .15) * energy;
}

static bool checkWire() {
    // Verify every wire position independently, including cross-byte fields.
    const int widths[] = {12,12,12,12,11,11,11,7};
    int position = 0;
    for (int field = 0; field < 8; ++field) {
        for (int bit = widths[field]-1; bit >= 0; --bit, ++position) {
            uint8_t wire[11]{}, rebuilt[11]{};
            int16_t fields[8]{};
            wire[position/8] = 128 >> (position%8);
            p25wire::unpack(wire, fields);
            for (int j=0; j<8; ++j)
                if (fields[j] != (j==field ? (1<<bit) : 0)) return false;
            p25wire::pack(fields, rebuilt);
            if (std::memcmp(wire, rebuilt, sizeof wire)) return false;
        }
    }
    return position == 88;
}

int main() {
    if (!checkWire()) return 1;
    bool ok = true;
    for (double level : {.04, .16, .48})
        for (int hz : {100, 140, 150, 200, 250}) ok &= check(hz, level);
    for (int hz : {212, 269, 299}) ok &= check(hz, 1400 * 1.8 / 32767, true);
    // Preserve quiet synthesis consistency where the pitch estimate is weak.
    for (int hz : {269, 274, 289}) ok &= check(hz, 350 * 1.8 / 32767, true);
    return ok ? 0 : 1;
}
