#include <cstdint>
#include "codec2_api.h"
extern "C" {
void *m17_make(int high,int lighter){
    auto codec = new CCodec2(high != 0);
    if(lighter)codec->lighter_voice();
    return codec;
}
void m17_release(void *p){delete static_cast<CCodec2*>(p);}
void m17_compress(void *p,const int16_t *pcm,uint8_t *bits){
    static_cast<CCodec2*>(p)->microphone_pitch(true);
    static_cast<CCodec2*>(p)->codec2_encode(bits,pcm);
}
void m17_expand(void *p,int16_t *pcm,const uint8_t *bits){
    static_cast<CCodec2*>(p)->codec2_decode(pcm,bits);
}
}
