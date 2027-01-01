#include <jni.h>
#include "../SpeechFilter.h"
#include <cstdint>
extern "C" {
void *conduit_p25_new();
void conduit_p25_drop(void*);
void conduit_p25_tx(void*, const int16_t*, uint8_t*);
void conduit_p25_rx(void*, int16_t*, const uint8_t*);
void conduit_p25_listen(void*, int16_t*, int32_t);
int32_t conduit_p25_finish(void*, int16_t*);
}


namespace {

struct Voice {
    SpeechFilter filter;
    void* codec=conduit_p25_new();
    ~Voice(){conduit_p25_drop(codec);}
    bool tx;
    explicit Voice(bool encode):tx(encode){}
};
}
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Imbe_create(JNIEnv*,jclass,jboolean tx){
    try{return reinterpret_cast<jlong>(new Voice(tx));}catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Imbe_destroy(JNIEnv*,jclass,jlong handle){
    delete reinterpret_cast<Voice*>(handle);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_Imbe_compress(
    JNIEnv* env,jclass,jlong handle,jshortArray samples){
    auto s=reinterpret_cast<Voice*>(handle);
    if(!s||!s->tx||!samples||env->GetArrayLength(samples)!=320)return nullptr;
    jshort raw[320],pcm[160];
    uint8_t bits[11]{};
    env->GetShortArrayRegion(samples,0,320,raw);
    if(env->ExceptionCheck())return nullptr;
    s->filter.process(raw,320,pcm);
    conduit_p25_tx(s->codec,pcm,bits);
    auto result=env->NewByteArray(11);
    if(result)env->SetByteArrayRegion(result,0,11,reinterpret_cast<jbyte*>(bits));
    return result;
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Imbe_expand(
    JNIEnv* env,jclass,jlong handle,jbyteArray data){
    auto s=reinterpret_cast<Voice*>(handle);
    if(!s||s->tx||!data||env->GetArrayLength(data)!=11)return nullptr;
    uint8_t bits[11];
    env->GetByteArrayRegion(data,0,11,reinterpret_cast<jbyte*>(bits));
    if(env->ExceptionCheck())return nullptr;
    jshort pcm[160]{};
    conduit_p25_rx(s->codec,pcm,bits);
    auto result=env->NewShortArray(160);
    if(result)env->SetShortArrayRegion(result,0,160,pcm);
    return result;
}

extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Imbe_listen(
    JNIEnv* env,jclass,jlong handle,jshortArray samples,jboolean enabled){
    auto s=reinterpret_cast<Voice*>(handle);
    if(!s||s->tx)return nullptr;
    jshort pcm[160]{};
    int count=160;
    if(samples){
        if(env->GetArrayLength(samples)!=160)return nullptr;
        env->GetShortArrayRegion(samples,0,160,pcm);
        if(env->ExceptionCheck())return nullptr;
        conduit_p25_listen(s->codec,pcm,enabled);
    }else{
        count=conduit_p25_finish(s->codec,pcm);
        if(count!=80)return nullptr;
    }
    auto result=env->NewShortArray(count);
    if(result)env->SetShortArrayRegion(result,0,count,pcm);
    return result;
}
