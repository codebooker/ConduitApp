#include <cstdint>
#include "P25Wire.h"
static_assert(sizeof(Word32)==4 && sizeof(Word16)==2);
extern "C" {
void *imbe_make() { return new imbe_vocoder_impl(); }
void imbe_release(void *instance) { delete static_cast<imbe_vocoder_impl*>(instance); }
void imbe_compress(void *instance,int16_t *pcm,uint8_t *bits) {
    p25wire::compress(*static_cast<imbe_vocoder_impl*>(instance),pcm,bits);
}
void imbe_expand(void *instance,int16_t *pcm,uint8_t *bits) {
    p25wire::expand(*static_cast<imbe_vocoder_impl*>(instance),pcm,bits);
}
}
