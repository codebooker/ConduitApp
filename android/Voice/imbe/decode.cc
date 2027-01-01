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
#include "P25Fixed.h"
#include "globals.h"
#include "imbe.h"
#include "ch_decode.h"
#include "sa_decode.h"
#include "sa_enh.h"
#include "v_synt.h"
#include "uv_synt.h"
#include "aux_sub.h"
#include "encode.h"
#include "dsp_sub.h"
#include "imbe_vocoder_impl.h"

#include <cstring>



void imbe_vocoder_impl::decode_init(IMBE_PARAM *imbe_param)
{
	v_synt_init();
	uv_synt_init();
	sa_decode_init();

	// Make previous frame for the first frame
	memset((char *)imbe_param, 0, sizeof(IMBE_PARAM));
	imbe_param->fund_freq = 0x0cf6474a;
	imbe_param->num_harms = 9;
	imbe_param->num_bands = 3;

}


void imbe_vocoder_impl::decode(IMBE_PARAM *imbe_param, Word16 *frame_vector, Word16 *snd)
{
	Word16 snd_tmp[FRAME];
	Word16 j;

	decode_frame_vector(imbe_param, frame_vector);
	v_uv_decode(imbe_param);
	sa_decode(imbe_param);
#if defined(CONDUIT_IMBE_662) || defined(CONDUIT_IMBE_663) || defined(CONDUIT_IMBE_664)
    // Retain the decoded spectrum. Trim the lowest harmonics gently
    // and lift consonants without boosting individual resonances.
    for (int i = 0; i < imbe_param->num_harms; ++i) {
        const double hz = (i + 1) * (8000. / 4294967296.) * imbe_param->fund_freq;
        const double low = std::min(1., std::max(0., (350. - hz) / 200.));
        const double gain = (1. - 0.15 * low) * (1. + 0.22 * hz / 4000.);
#if defined(CONDUIT_IMBE_663) || defined(CONDUIT_IMBE_664)
        // Shift a little energy from the fundamental to the low mids on
        // deeper voices. Ease the upper boost as the pitch rises.
        const auto unit = [](double x) { return std::min(1., std::max(0., x)); };
        const double deep = unit((180. - hz / (i + 1)) / 60.);
        const double lower = unit((350. - hz) / 100.);
        const double bass = unit((240. - hz) / 80.);
        const double presence = unit((hz - 750.) / 650.);
        const double tone = (0.067 * lower - 0.147 * bass) * deep
                          + (0.091 * deep - 0.055) * presence;
#if defined(CONDUIT_IMBE_664)
        // Rebalance the lower register for the pitch-normalized noise bands.
        const double color = 0.4 * (0.115 * lower - 0.23 * bass + 0.07 * presence) * deep;
#else
        constexpr double color = 0.;
#endif
        const double sample = imbe_param->sa[i] * gain * (1. + tone + color) + 0.5;
#else
        const double sample = imbe_param->sa[i] * gain + 0.5;
#endif
        imbe_param->sa[i] = static_cast<Word16>(std::min(32767., std::max(0., sample)));
    }
#else
	sa_enh(imbe_param);
#endif
	v_synt(imbe_param, snd);
	uv_synt(imbe_param, snd_tmp);

	for(j = 0; j < FRAME; j++)
		snd[j] = add(snd[j], snd_tmp[j]);
}
