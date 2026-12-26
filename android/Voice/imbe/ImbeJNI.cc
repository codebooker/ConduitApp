#include <jni.h>
#include "../SpeechFilter.h"
#include "P25Wire.h"

namespace {
static_assert(sizeof(Word32)==4 && sizeof(Word16)==2);
struct Voice {
    SpeechFilter filter;
    imbe_vocoder_impl codec;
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
    p25wire::compress(s->codec,pcm,bits);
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
    p25wire::expand(s->codec,pcm,bits);
    auto result=env->NewShortArray(160);
    if(result)env->SetShortArrayRegion(result,0,160,pcm);
    return result;
}
