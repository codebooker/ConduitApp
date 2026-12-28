#include "../SpeechFilter.h"
#include <jni.h>
#include <new>
extern "C" JNIEXPORT jint JNICALL Java_local_relay_voice_PcmFilter_swapProfile(JNIEnv*,jclass,jint value){
    int previous=SpeechFilter::nextProfile;
    SpeechFilter::nextProfile=value;
    return previous;
}
extern "C" JNIEXPORT jdouble JNICALL Java_local_relay_voice_PcmFilter_peak(JNIEnv*,jclass,jlong handle){
    return reinterpret_cast<SpeechFilter*>(handle)->measuredPeak;
}

extern "C" JNIEXPORT jdouble JNICALL Java_local_relay_voice_PcmFilter_swapTrim(JNIEnv*,jclass,jdouble value){
    double previous=SpeechFilter::nextTrim;
    SpeechFilter::nextTrim=std::clamp(double(value),0.06,2.0);
    return previous;
}

extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_PcmFilter_create(JNIEnv*,jclass){
    return reinterpret_cast<jlong>(new(std::nothrow) SpeechFilter());
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_PcmFilter_destroy(JNIEnv*,jclass,jlong handle){
    delete reinterpret_cast<SpeechFilter*>(handle);
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_PcmFilter_filter(
    JNIEnv* env,jclass,jlong handle,jshortArray samples){
    auto s=reinterpret_cast<SpeechFilter*>(handle);
    if(!s||!samples||env->GetArrayLength(samples)!=320)return nullptr;
    jshort raw[320],pcm[160];
    env->GetShortArrayRegion(samples,0,320,raw);
    if(env->ExceptionCheck())return nullptr;
    s->process(raw,320,pcm);
    auto result=env->NewShortArray(160);
    if(result)env->SetShortArrayRegion(result,0,160,pcm);
    return result;
}

// Offline DMR and Codec2 group several 20 ms frames under one gain decision.
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_PcmFilter_previewBlock(
    JNIEnv* env,jclass,jlong handle,jshortArray samples,jboolean normalRamp){
    auto s=reinterpret_cast<SpeechFilter*>(handle);
    if(!s||!samples)return nullptr;
    const int n=env->GetArrayLength(samples);
    if(n!=640&&n!=960)return nullptr;
    jshort raw[960],pcm[480];
    env->GetShortArrayRegion(samples,0,n,raw);
    if(env->ExceptionCheck())return nullptr;
    s->process(raw,n,pcm,normalRamp?SpeechFilter::Ramp::Normal:SpeechFilter::Ramp::M17Low);
    auto result=env->NewShortArray(n/2);
    if(result)env->SetShortArrayRegion(result,0,n/2,pcm);
    return result;
}
