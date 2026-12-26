#include <jni.h>
#include "inc/gsm.h"

#define GSM_METHOD(name) Java_local_relay_voice_GsmVoice_##name
extern "C" JNIEXPORT jlong JNICALL GSM_METHOD(create)(JNIEnv*,jclass){
    return reinterpret_cast<jlong>(gsm_create());
}
extern "C" JNIEXPORT void JNICALL GSM_METHOD(destroy)(JNIEnv*,jclass,jlong h){
    if(h) gsm_destroy(reinterpret_cast<gsm>(h));
}
extern "C" JNIEXPORT jbyteArray JNICALL GSM_METHOD(compress)(JNIEnv* env,jclass,jlong h,jshortArray samples){
    if(!h || !samples) return nullptr;
    int length=env->GetArrayLength(samples);
    if(length!=160 && length!=640) return nullptr;
    int frames=length/160;
    jshort pcm[640];
    gsm_byte data[132];
    env->GetShortArrayRegion(samples,0,length,pcm);
    if(env->ExceptionCheck()) return nullptr;
    for(int i=0;i<frames;i++) gsm_encode(reinterpret_cast<gsm>(h),pcm+i*160,data+i*33);
    auto result=env->NewByteArray(frames*33);
    if(result) env->SetByteArrayRegion(result,0,frames*33,reinterpret_cast<jbyte*>(data));
    return result;
}
// Decode every valid frame to preserve GSM predictor state. Idle packets
// reuse one frame of native scratch and never create a Java PCM array.
static int decode(JNIEnv* env,jlong h,jbyteArray input,jshort* pcm,int stride){
    if(!h || !input) return 0;
    int length=env->GetArrayLength(input);
    if(length<33 || length>198 || length%33) return 0;
    int frames=length/33;
    gsm_byte data[198];
    env->GetByteArrayRegion(input,0,length,reinterpret_cast<jbyte*>(data));
    if(env->ExceptionCheck()) return 0;
    // Reject the entire packet before touching predictor history.
    for(int i=0;i<frames;i++) if((data[i*33]>>4)!=13) return 0;
    for(int i=0;i<frames;i++) if(gsm_decode(reinterpret_cast<gsm>(h),data+i*33,pcm+i*stride)) return 0;
    return frames;
}
extern "C" JNIEXPORT jboolean JNICALL GSM_METHOD(advance)(JNIEnv* env,jclass,jlong h,jbyteArray input){
    jshort scratch[160];
    return decode(env,h,input,scratch,0)>0 ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jshortArray JNICALL GSM_METHOD(expand)(JNIEnv* env,jclass,jlong h,jbyteArray input){
    jshort pcm[960];
    int frames=decode(env,h,input,pcm,160);
    if(!frames)return nullptr;
    auto result=env->NewShortArray(frames*160);
    if(result) env->SetShortArrayRegion(result,0,frames*160,pcm);
    return result;
}
