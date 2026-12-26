// Relay adaptation 2026-12-13. See README.md in this directory.
/*
 * Project 25 IMBE Encoder/Decoder Fixed-Point implementation
 * Developed by Pavel Yazev E-mail: pyazev@gmail.com
 * Version 1.0 (c) Copyright 2009
 */
/* -*- c++ -*- */
#ifndef INCLUDED_IMBE_VOCODER_IMPL_H
#define INCLUDED_IMBE_VOCODER_IMPL_H

#include <cstdint>
#include <cstring>

#include "imbe.h"
#include "dsp_sub.h"
#include "P25Fixed.h"
#include "math_sub.h"
#include "encode.h"
#include "decode.h"

class imbe_vocoder_impl
{
public:
    imbe_vocoder_impl();
    void imbe_encode(int16_t* fields, int16_t* samples) {
        encode(&my_imbe_param, fields, samples);
    }
    void imbe_decode(int16_t* fields, int16_t* samples) {
        decode(&my_imbe_param, fields, samples);
    }
#ifdef CONDUIT_PITCH_TEST
    int measured_pitch() const { return my_imbe_param.pitch; }
#endif
private:
    IMBE_PARAM my_imbe_param{};
    Word16 prev_pitch{}, prev_prev_pitch{}, prev_e_p{}, prev_prev_e_p{};
    UWord32 seed{1};
    Word16 rand_gen(void);
	Word16 num_harms_prev1{};
	Word32 sa_prev1[NUM_HARMS_MAX + 2]{};
	Word16 num_harms_prev2{};
	Word32 sa_prev2[NUM_HARMS_MAX + 2]{};
	Word16 uv_mem[105]{};
	UWord32 ph_mem[NUM_HARMS_MAX]{};
	Word16 num_harms_prev3{};
	Word32 fund_freq_prev{};
	Word16 vu_dsn_prev[NUM_HARMS_MAX]{};
	Word16 sa_prev3[NUM_HARMS_MAX]{};
	Word32 th_max{};
	Word16 v_uv_dsn[NUM_BANDS_MAX]{};
	Word16 wr_array[FFTLENGTH / 2 + 1]{};
	Word16 wi_array[FFTLENGTH / 2 + 1]{};
	Word16 pitch_est_buf[PITCH_EST_BUF_SIZE]{};
	Word16 pitch_ref_buf[PITCH_EST_BUF_SIZE]{};
	Word32 dc_rmv_mem{};
	Cmplx16 fft_buf[FFTLENGTH]{};
	Word16 pe_lpf_mem[PE_LPF_ORD]{};

	/* member functions */
	void idct(Word16 *in, Word16 m_lim, Word16 i_lim, Word16 *out);
	void dct(Word16 *in, Word16 m_lim, Word16 i_lim, Word16 *out);
	void fft_init(void);
	void fft(Word16 *datam1, Word16 nn, Word16 isign);
	void encode(IMBE_PARAM *imbe_param, Word16 *frame_vector, Word16 *snd);
	void pitch_est_init(void);
	Word32 autocorr(Word16 *sigin, Word16 shift, Word16 scale_shift);
	void e_p(Word16 *sigin, Word16 *res_buf);
	void pitch_est(IMBE_PARAM *imbe_param, Word16 *frames_buf);
	void sa_decode_init(void);
	void sa_decode(IMBE_PARAM *imbe_param);
	void sa_encode_init(void);
	void sa_encode(IMBE_PARAM *imbe_param);
	void uv_synt_init(void);
	void uv_synt(IMBE_PARAM *imbe_param, Word16 *snd);
	void v_synt_init(void);
	void v_synt(IMBE_PARAM *imbe_param, Word16 *snd);
	void pitch_ref_init(void);
	Word16 voiced_sa_calc(Word32 num, Word16 den);
	Word16 unvoiced_sa_calc(Word32 num, Word16 den);
	void v_uv_det(IMBE_PARAM *imbe_param, Cmplx16 *fft_buf);
	void decode_init(IMBE_PARAM *imbe_param);
	void decode(IMBE_PARAM *imbe_param, Word16 *frame_vector, Word16 *snd);
	void encode_init(void);
};

#endif /* INCLUDED_IMBE_VOCODER_IMPL_H */
