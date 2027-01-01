#include <cstdint>
extern "C" {
void *conduit_p25_new();
void conduit_p25_drop(void*);
void conduit_p25_tx(void*, const int16_t*, uint8_t*);
void conduit_p25_rx(void*, int16_t*, const uint8_t*);
void conduit_p25_listen(void*, int16_t*, int32_t);
int32_t conduit_p25_finish(void*, int16_t*);
}
extern "C" {
void *imbe_make(){return conduit_p25_new();}
void imbe_release(void *p){conduit_p25_drop(p);}
void imbe_compress(void *p,int16_t *pcm,uint8_t *bits){conduit_p25_tx(p,pcm,bits);}
void imbe_expand(void *p,int16_t *pcm,uint8_t *bits){conduit_p25_rx(p,pcm,bits);}
}
