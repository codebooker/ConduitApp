// Each Java Codec2 owns one encoder or decoder for the lifetime of a stream.
#include <jni.h>
#include <cstdint>
#include <new>
#include "codec2_api.h"
#include "../SpeechFilter.h"

namespace {
struct Stream {
    CCodec2 codec;
    SpeechFilter filter;
    const bool high;
    const bool encoder;
    Stream(bool h,bool e):codec(h),high(h),encoder(e){}
    int bytes() const {return high?16:8;}
};
}

extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Codec2_create(
        JNIEnv*,jclass,jboolean high,jboolean encoder,jboolean lighter){
    try {
        auto stream=new Stream(high,encoder);
        if(lighter&&!encoder)stream->codec.lighter_voice();
        return reinterpret_cast<jlong>(stream);
    }
    catch(...){return 0;}
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Codec2_destroy(
        JNIEnv*,jclass,jlong handle){
    delete reinterpret_cast<Stream*>(handle);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_Codec2_compress(
        JNIEnv* env,jclass,jlong handle,jshortArray data){
    auto s=reinterpret_cast<Stream*>(handle);
    if(!s||!s->encoder||!data)return nullptr;
    int count=env->GetArrayLength(data);
    if(count!=320&&count!=640)return nullptr;
    jshort samples[320];
    unsigned char bits[16]={};
    jshort raw[640];
    env->GetShortArrayRegion(data,0,count,count==640?raw:samples);
    if(env->ExceptionCheck())return nullptr;
    if(count==640)s->filter.process(raw,count,samples,
        s->high?SpeechFilter::Ramp::Normal:SpeechFilter::Ramp::M17Low);
    try {
        s->codec.microphone_pitch(count==640);
        s->codec.codec2_encode(bits,samples);
        if(s->high)s->codec.codec2_encode(bits+8,samples+160);
    } catch(...){return nullptr;}
    auto result=env->NewByteArray(s->bytes());
    if(result)env->SetByteArrayRegion(result,0,s->bytes(),reinterpret_cast<jbyte*>(bits));
    return result;
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Codec2_expand(
        JNIEnv* env,jclass,jlong handle,jbyteArray data){
    auto s=reinterpret_cast<Stream*>(handle);
    if(!s||s->encoder||!data||env->GetArrayLength(data)!=s->bytes())return nullptr;
    jshort samples[320]={};
    unsigned char bits[16]={};
    env->GetByteArrayRegion(data,0,s->bytes(),reinterpret_cast<jbyte*>(bits));
    if(env->ExceptionCheck())return nullptr;
    try {
        s->codec.codec2_decode(samples,bits);
        if(s->high)s->codec.codec2_decode(samples+160,bits+8);
    } catch(...){return nullptr;}
    auto result=env->NewShortArray(320);
    if(result)env->SetShortArrayRegion(result,0,320,samples);
    return result;
}
