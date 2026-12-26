/*
 * Project 25 IMBE Encoder/Decoder Fixed-Point implementation
 * Developed by Pavel Yazev E-mail: pyazev@gmail.com
 * Version 1.0 (c) Copyright 2009
 */

// Conduit 2026-12-25. Per-stream state is initialized at declaration.
#include "imbe_vocoder_impl.h"

imbe_vocoder_impl::imbe_vocoder_impl() {
    decode_init(&my_imbe_param);
    encode_init();
}
