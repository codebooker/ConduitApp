#pragma once
// Source compatibility for JNI. Each handle belongs to one stream and direction.
#include <cstdint>
#include <cstring>
extern "C" {
void *conduit_r2_trial_new();
void conduit_r2_trial_free(void*);
void *conduit_r2_star_new();
void conduit_r2_star_free(void*);
int32_t conduit_r2_star_word(void*,const int16_t*,uint8_t*);
void *conduit_r2_rx_init(uint8_t);
void conduit_r2_rx_drop(void*);
void conduit_r2_rx_frame(void*,const uint8_t*,size_t,int16_t*);
int32_t conduit_encode49(void*,const int16_t*,uint8_t*);
int32_t conduit_pack49(const uint8_t*,uint8_t*);
}
struct half_voice_encoder;
struct half_voice_decoder;
struct star_voice_encoder;
struct star_voice_decoder;
inline auto half_voice_encoder_new(){return static_cast<half_voice_encoder*>(conduit_r2_trial_new());}
inline auto star_voice_encoder_new(){return static_cast<star_voice_encoder*>(conduit_r2_star_new());}
inline auto half_voice_decoder_new(){return static_cast<half_voice_decoder*>(conduit_r2_rx_init(2));}
inline auto star_voice_decoder_new(){return static_cast<star_voice_decoder*>(conduit_r2_rx_init(1));}
inline void star_voice_encoder_free(star_voice_encoder* p){conduit_r2_star_free(p);}
inline void half_voice_encoder_free(half_voice_encoder* p){conduit_r2_trial_free(p);}
inline void half_voice_decoder_free(half_voice_decoder* p){conduit_r2_rx_drop(p);}
inline void star_voice_decoder_free(star_voice_decoder* p){conduit_r2_rx_drop(p);}
inline void half_voice_decode_packed(half_voice_decoder* p,const uint8_t* b,int16_t* x){conduit_r2_rx_frame(p,b,9,x);}
inline void half_voice_decode(half_voice_decoder* p,const uint8_t* b,int16_t* x){conduit_r2_rx_frame(p,b,49,x);}
inline void star_voice_decode(star_voice_decoder* p,const uint8_t* b,int16_t* x){conduit_r2_rx_frame(p,b,9,x);}
inline void half_voice_encode(half_voice_encoder* p,const int16_t* x,uint8_t* b){
    if(conduit_encode49(p,x,b)!=0) std::memset(b,0,49);
}
inline void half_voice_pack(const uint8_t* b,uint8_t* word){conduit_pack49(b,word);}
inline void star_voice_encode(star_voice_encoder* p,const int16_t* x,uint8_t* b){
    constexpr uint8_t lead[9]={188,15,168,162,0,129,16,241,61};
    if(conduit_r2_star_word(p,x,b)!=1) std::memcpy(b,lead,sizeof lead);
}
