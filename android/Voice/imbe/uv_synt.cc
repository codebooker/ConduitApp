// Relay adaptation 2026-12-13. See README.md in this directory.
/*
 * Project 25 IMBE Encoder/Decoder Fixed-Point implementation
 * Developed by Pavel Yazev E-mail: pyazev@gmail.com
 * Version 1.0 (c) Copyright 2009
 *
 * This is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3, or (at your option)
 * any later version.
 *
 * The software is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this; see the file COPYING.  If not, write to the Free
 * Software Foundation, Inc., 51 Franklin Street, Boston, MA
 * 02110-1301, USA.
 */

#if defined(CONDUIT_IMBE_662) || defined(CONDUIT_IMBE_663) || defined(CONDUIT_IMBE_664)
#include <algorithm>
#include <cmath>
#endif
#if defined(CONDUIT_IMBE_664)
#include <complex>
#endif
#include "P25Fixed.h"
#include "imbe.h"
#include "aux_sub.h"
#include "dsp_sub.h"
#include "math_sub.h"
#include "uv_synt.h"
#include "rand_gen.h"
#include "tbls.h"
#include "encode.h"
#include "imbe_vocoder_impl.h"




void imbe_vocoder_impl::uv_synt_init(void)
{
	fft_init();
	v_zap(uv_mem, 105);
}






#if defined(CONDUIT_IMBE_664)
// Construct the unvoiced part in floating point. Keep the packet timing
// and overlap of the fixed-point receiver and round only at the PCM boundary.
void imbe_vocoder_impl::uv_synt(IMBE_PARAM *p, Word16 *snd)
{
    using Bin = std::complex<double>;
    constexpr double tau = 6.283185307179586;
    constexpr int n = 256;
    Bin x[n]{};
    const double width = p->fund_freq * (n / 4294967296.);
    if (width >= 1.) {
        // Each harmonic covers approximately width bins. Normalize its
        // power independently of pitch and preserve detail above 3.15 kHz.
        const double scale = std::sqrt(4. / width);
        for (int k = 1; k < n / 2; ++k) {
            const int i = int(k / width + 0.5) - 1;
            if (i < 0 || i >= p->num_harms || i >= NUM_HARMS_MAX || p->v_uv_dsn[i])
                continue;
            const double phase = tau * rand_gen() / 65536.;
            (void)rand_gen(); // Retain two draws per bin as in the I/Q path.
            const double edge = std::min(1., std::max(0., (k - 101.) / 12.));
            const double gain = scale * (0.32 + 0.18 * edge);
            x[k] = std::polar(gain * std::max(0, int(p->sa[i])), phase);
        }
    }

    // Unnormalized inverse FFT of a one-sided spectrum. The real part
    // is the sum of the individual cosines at their assigned amplitudes.
    for (int i = 1, j = 0; i < n; ++i) {
        int bit = n / 2;
        while (j & bit) {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if (i < j) std::swap(x[i], x[j]);
    }
    for (int len = 2; len <= n; len *= 2) {
        const Bin step = std::polar(1., tau / len);
        for (int start = 0; start < n; start += len) {
            Bin w = 1.;
            for (int k = start; k < start + len / 2; ++k) {
                const Bin y = x[k + len / 2] * w;
                x[k + len / 2] = x[k] - y;
                x[k] += y;
                w *= step;
            }
        }
    }
    const auto pcm = [](double y) {
        return Word16(std::min(32767., std::max(-32768., std::round(y))));
    };
    for (int j = 0; j < FRAME; ++j) {
        if (j < 56) snd[j] = uv_mem[j];
        else if (j > 104) snd[j] = pcm(x[j - 32].real());
        else {
            const double t = (j - 55) / 50.;
            const double mix = (1. - t) * uv_mem[j] + t * x[j - 32].real();
            snd[j] = pcm(mix / std::hypot(1. - t, t));
        }
    }
    for (int j = 0; j < 105; ++j) uv_mem[j] = pcm(x[128 + j].real());
}
#else
void imbe_vocoder_impl::uv_synt(IMBE_PARAM *imbe_param, Word16 *snd)
{
	Cmplx16 Uw[FFTLENGTH];
	Word16 i, index_a, index_b, index_aux, ha, hb, *v_uv_dsn_ptr, *sa_ptr, sa;
    Word32 fund_freq, fund_freq_2, fund_freq_acc_a, fund_freq_acc_b;

	sa_ptr       = imbe_param->sa;
	v_uv_dsn_ptr = imbe_param->v_uv_dsn;
	fund_freq    = imbe_param->fund_freq;
	fund_freq_2  = L_shr(fund_freq, 1);

	v_zap((Word16 *)&Uw, 2 * FFTLENGTH);

	fund_freq_acc_a = L_sub(fund_freq, fund_freq_2);
	fund_freq_acc_b = L_add(fund_freq, fund_freq_2);

	for(i = 0; i < imbe_param->num_harms; i++)
	{
		ha = extract_h(fund_freq_acc_a);
		hb = extract_h(fund_freq_acc_b);
		index_a = (ha >> 8) + ((ha & 0xFF)?1:0);
		index_b = (hb >> 8) + ((hb & 0xFF)?1:0);

		index_aux = 256 - index_a;

		sa = shl(*sa_ptr, 3);

		if(*v_uv_dsn_ptr++)
		{
			while(index_a < index_b)
			{
				Uw[index_a].re   = Uw[index_a].im   = 0;
				Uw[index_aux].re = Uw[index_aux].im = 0;
				index_a++;
				index_aux--;
			}
		}
		else
		{
			while(index_a < index_b)
			{
				Uw[index_a].re = mult(sa, rand_gen());
				Uw[index_a].im = mult(sa, rand_gen());
				//Uw[index_a].re = sa;
				//Uw[index_a].im = sa;

				Uw[index_aux].re = Uw[index_a].re;
				Uw[index_aux].im = negate(Uw[index_a].im);
				index_a++;
				index_aux--;
			}
		}

		fund_freq_acc_a = L_add(fund_freq_acc_a, fund_freq);
		fund_freq_acc_b = L_add(fund_freq_acc_b, fund_freq);
		sa_ptr++;
	}

/*
	j = 128;
	for(i = 0; i < 128; i++)
		Uw_tmp[j++] = Uw[i];

	j = 128;
	for(i = 0; i < 128; i++)
		Uw_tmp[i] = Uw[j++];

	for(i = 0; i < 256; i++)
		Uw[i] = Uw_tmp[i];
*/


	fft((Word16 *)&Uw, FFTLENGTH, -1);

	for(i = 0; i < 105; i++)
		snd[i] = uv_mem[i];

	index_aux = 73;
	for(i = 105; i < FRAME; i++)
		snd[i] = shl(Uw[index_aux++].re, 3);


	// Weighted Overlap Add Algorithm
	index_aux = 24;
	index_a   = 0;
	index_b   = 48;
	for(i = 56; i < 105; i++)
	{
#if defined(CONDUIT_IMBE_662) || defined(CONDUIT_IMBE_663) || defined(CONDUIT_IMBE_664)
        // Independent noise blocks need a constant-power crossfade.
        // Linear weights alone dip by 3 dB at every frame midpoint.
        const double t = (i - 55) / 50.;
        const double u = 1. - t;
        const double x = snd[i] * u + shl(Uw[index_aux].re, 3) * t;
        const double mix = std::round(x / std::sqrt(t*t + u*u));
        snd[i] = static_cast<Word16>(std::min(32767., std::max(-32768., mix)));
#else
		snd[i] = extract_h(L_add(L_mult(snd[i], ws[index_b]), L_mult(shl(Uw[index_aux].re, 3), ws[index_a])));
#endif

		index_aux++;
		index_a++;
		index_b--;
	}

	index_aux = 128;
	for(i = 0; i < 105; i++)
		uv_mem[i] = shl(Uw[index_aux++].re, 3);
}
#endif
