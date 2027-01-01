// Offline decoder for p25_interop.py. Build separately against mbelib
// 9a04ed5c78176a9965f3d43f7aa1b1f5330e771f. No app linkage.
// cc -I"$MBE" p25_mbelib.c "$MBE"/{mbelib,imbe7200x4400,ecc}.c -lm -o p25_mbelib
#include <stdio.h>
#include <mbelib.h>

int main(int argc, char **argv) {
    if (argc != 2 || argv[1][0] != 'd') return 1;
    mbe_parms cur = {0}, prev = {0}, enhanced = {0};
    mbe_initMbeParms(&cur, &prev, &enhanced);
    unsigned char frame[11];
    size_t n;
    while ((n = fread(frame, 1, 11, stdin))) {
        if (n != 11) return 2;
        char bits[88], status[32] = {0};
        short pcm[160];
        int errors = 0, corrected = 0;
        for (int i = 0; i < 88; i++)
            bits[i] = (frame[i / 8] >> (7 - i % 8)) & 1;
        mbe_processImbe4400Data(pcm, &errors, &corrected, status, bits,
                                &cur, &prev, &enhanced, 3);
        if (errors || corrected || status[0] || cur.repeat) return 3;
        for (int i = 0; i < 160; i++) {
            putchar((unsigned short)pcm[i] & 255);
            putchar((unsigned short)pcm[i] >> 8);
        }
    }
    return ferror(stdin) || fflush(stdout) || ferror(stdout);
}
