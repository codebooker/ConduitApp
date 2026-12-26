#include <jni.h>
#include <cstdint>
extern "C" void burst(uint32_t src,uint32_t dst,uint32_t stream,uint32_t seq,int end,const uint8_t *in,uint8_t *out,uint32_t endpoint,uint8_t slot);

extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_HomebrewSender_packet(
        JNIEnv* env,jclass,jint src,jint endpoint,jint dst,jint slot,jint stream,jint seq,jboolean end,jbyteArray speech){
    if(src<1000000||src>9999999||endpoint/100!=src||dst<=0||dst>0xffffff||
       (slot!=1&&slot!=2)||!stream||seq<0||(!seq&&end))return nullptr;
    uint8_t input[27]{},out[55]{};
    if(seq&&!end){
        if(!speech||env->GetArrayLength(speech)!=27)return nullptr;
        env->GetByteArrayRegion(speech,0,27,reinterpret_cast<jbyte*>(input));
        if(env->ExceptionCheck())return nullptr;
    }else if(speech)return nullptr;
    burst(src,dst,stream,seq,end,input,out,endpoint,slot);
    auto result=env->NewByteArray(55);
    if(result)env->SetByteArrayRegion(result,0,55,reinterpret_cast<jbyte*>(out));
    return result;
}
