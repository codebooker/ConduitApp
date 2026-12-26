#include "../SpeechFilter.h"
#include "MobileVoice.h"
#include <jni.h>
#include <new>

namespace {
struct Stream {
    SpeechFilter filter;
    half_voice_encoder *tx;
    half_voice_decoder *rx;
    explicit Stream(bool encoder):tx(encoder?half_voice_encoder_new():nullptr),rx(encoder?nullptr:half_voice_decoder_new()){}
    ~Stream(){if(tx)half_voice_encoder_free(tx);if(rx)half_voice_decoder_free(rx);}
};
}
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_YsfVoice_create(JNIEnv*,jclass,jboolean tx){
    try{
        auto s=new Stream(tx);
        if(!s->tx&&!s->rx){delete s;return 0;}
        return reinterpret_cast<jlong>(s);
    }catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_YsfVoice_destroy(JNIEnv*,jclass,jlong handle){
    delete reinterpret_cast<Stream*>(handle);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_YsfVoice_compress(
    JNIEnv* env,jclass,jlong handle,jshortArray samples){
    auto s=reinterpret_cast<Stream*>(handle);
    if(!s||!s->tx||!samples)return nullptr;
    int count=env->GetArrayLength(samples);
    if(count!=1280&&count!=1600)return nullptr;
    int words=count/320;
    jshort raw[1600],pcm[160];
    uint8_t speech[245]{};
    env->GetShortArrayRegion(samples,0,count,raw);
    if(env->ExceptionCheck())return nullptr;
    try{
        for(int i=0;i<words;i++){
            s->filter.process(raw+320*i,320,pcm);
            half_voice_encode(s->tx,pcm,speech+49*i);
        }
    }catch(...){return nullptr;}
    auto result=env->NewByteArray(words*49);
    if(result)env->SetByteArrayRegion(result,0,words*49,reinterpret_cast<jbyte*>(speech));
    return result;
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_YsfVoice_expand(
    JNIEnv* env,jclass,jlong handle,jbyteArray data){
    auto s=reinterpret_cast<Stream*>(handle);
    if(!s||!s->rx||!data)return nullptr;
    int count=env->GetArrayLength(data);
    if(count!=196&&count!=245)return nullptr;
    int words=count/49;
    uint8_t speech[245]{};
    env->GetByteArrayRegion(data,0,count,reinterpret_cast<jbyte*>(speech));
    if(env->ExceptionCheck())return nullptr;
    for(auto bit:speech)if(bit>1)return nullptr;
    jshort pcm[800]{};
    try{
        for(int i=0;i<words;i++)half_voice_decode(s->rx,speech+49*i,pcm+160*i);
    }catch(...){return nullptr;}
    auto result=env->NewShortArray(words*160);
    if(result)env->SetShortArrayRegion(result,0,words*160,pcm);
    return result;
}
