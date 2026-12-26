#include "Voice/SpeechFilter.h"
#include <jni.h>
#include "MobileVoice.h"
#include <memory>
#include <vector>
using Samples=std::vector<short>;

extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Main_decode(JNIEnv* env,jclass,jbyteArray data){
    int n=env->GetArrayLength(data);
    if(n<27||n%27||n>6750)return nullptr;
    std::vector<uint8_t> bytes(n);
    env->GetByteArrayRegion(data,0,n,reinterpret_cast<jbyte*>(bytes.data()));
    Samples pcm(n/9*160);
    auto decoder=half_voice_decoder_new();
    if(!decoder)return nullptr;
    for(int i=0;i<n;i+=9)half_voice_decode_packed(decoder,bytes.data()+i,pcm.data()+160*(i/9));
    half_voice_decoder_free(decoder);
    auto a=env->NewShortArray(pcm.size());
    if(a)env->SetShortArrayRegion(a,0,pcm.size(),pcm.data());
    return a;
}

extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Main_newDecoder(JNIEnv*,jclass){
    return reinterpret_cast<jlong>(half_voice_decoder_new());
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Main_freeDecoder(JNIEnv*,jclass,jlong ptr){
    if(ptr)half_voice_decoder_free(reinterpret_cast<half_voice_decoder*>(ptr));
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Main_chunk(JNIEnv* env,jclass,jlong ptr,jbyteArray data){
    if(!ptr||env->GetArrayLength(data)!=27)return nullptr;
    uint8_t bits[27];short samples[480]={};
    env->GetByteArrayRegion(data,0,27,reinterpret_cast<jbyte*>(bits));
    for(int i=0;i<3;i++)half_voice_decode_packed(reinterpret_cast<half_voice_decoder*>(ptr),bits+9*i,samples+160*i);
    auto out=env->NewShortArray(480);
    if(out)env->SetShortArrayRegion(out,0,480,samples);
    return out;
}

// Live 16 kHz mono capture -> 8 kHz speech -> three protected AMBE+2 frames.
// Maintain the anti-alias filter and encoder history across all bursts.
extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Main_starDecoder(JNIEnv*,jclass){
    return reinterpret_cast<jlong>(star_voice_decoder_new());
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Main_freeStar(JNIEnv*,jclass,jlong ptr){
    if(ptr)star_voice_decoder_free(reinterpret_cast<star_voice_decoder*>(ptr));
}
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Main_starFrame(JNIEnv* env,jclass,jlong ptr,jbyteArray data){
    if(!ptr||env->GetArrayLength(data)!=9)return nullptr;
    uint8_t frame[9];short pcm[160]={};
    env->GetByteArrayRegion(data,0,9,reinterpret_cast<jbyte*>(frame));
    star_voice_decode(reinterpret_cast<star_voice_decoder*>(ptr),frame,pcm);
    auto out=env->NewShortArray(160);
    if(out)env->SetShortArrayRegion(out,0,160,pcm);
    return out;
}
struct TxSpeech {
    half_voice_encoder *codec;
    star_voice_encoder *star;
    SpeechFilter filter;
    TxSpeech(bool dv):codec(dv?nullptr:half_voice_encoder_new()),star(dv?star_voice_encoder_new():nullptr){
    }
    ~TxSpeech(){if(star)star_voice_encoder_free(star);if(codec)half_voice_encoder_free(codec);}
    void encode(const short *src,uint8_t *dst){
        short samples[480];
        int count=star?320:960;
        filter.process(src,count,samples);
        for(int k=0;k<count/320;k++){
            short *speech=samples+160*k;
            uint8_t bits[49]={};
            if(star){star_voice_encode(star,speech,dst);continue;}
            half_voice_encode(codec,speech,bits);half_voice_pack(bits,dst+9*k);
        }
    }
};
// Preview the same packet sizes, continuous filter, trim and encoder state
// as Parrot. Pad a partial recording and flush one silent packet on release.
// Return decoder samples directly so transmit gain remains audible.
extern "C" JNIEXPORT jshortArray JNICALL Java_local_relay_voice_Main_render(
        JNIEnv* env,jclass,jshortArray src,jint mode) try {
    if(!src||mode<1||mode>3)return nullptr;
    int n=env->GetArrayLength(src);
    if(n<1||n>320000)return nullptr;
    int block=mode==3?960:320;
    int padded=((n+block-1)/block+1)*block;
    Samples input(padded),output(padded/2);
    env->GetShortArrayRegion(src,0,n,input.data());
    if(env->ExceptionCheck())return nullptr;
    if(mode==1){
        SpeechFilter filter;
        for(int i=0;i<padded;i+=block)
            filter.process(input.data()+i,block,output.data()+i/2);
    }else{
        bool star=mode==2;
        TxSpeech tx(star);
        if(!tx.codec&&!tx.star)return nullptr;
        std::unique_ptr<star_voice_decoder,decltype(&star_voice_decoder_free)> dv(
            star?star_voice_decoder_new():nullptr,star_voice_decoder_free);
        std::unique_ptr<half_voice_decoder,decltype(&half_voice_decoder_free)> dmr(
            star?nullptr:half_voice_decoder_new(),half_voice_decoder_free);
        if(!dv&&!dmr)return nullptr;
        for(int i=0;i<padded;i+=block){
            uint8_t packet[27]={};
            tx.encode(input.data()+i,packet);
            short* pcm=output.data()+i/2;
            if(star)star_voice_decode(dv.get(),packet,pcm);
            else for(int k=0;k<3;k++)half_voice_decode_packed(dmr.get(),packet+9*k,pcm+160*k);
        }
    }
    auto result=env->NewShortArray(output.size());
    if(result)env->SetShortArrayRegion(result,0,output.size(),output.data());
    return result;
} catch(...){return nullptr;}

extern "C" JNIEXPORT jlong JNICALL Java_local_relay_voice_Parrot_create(JNIEnv*,jclass,jboolean dv){
    auto p=new TxSpeech(dv);
    if(!p->codec&&!p->star){delete p;return 0;}
    return reinterpret_cast<jlong>(p);
}
extern "C" JNIEXPORT void JNICALL Java_local_relay_voice_Parrot_free(JNIEnv*,jclass,jlong p){
    delete reinterpret_cast<TxSpeech*>(p);
}
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_Parrot_encode(JNIEnv* env,jclass,jlong p,jshortArray src){
    auto encoder=reinterpret_cast<TxSpeech*>(p);
    if(!encoder)return nullptr;
    int n=encoder->star?320:960,bytes=encoder->star?9:27;
    if(env->GetArrayLength(src)!=n)return nullptr;
    short samples[960];uint8_t packet[27]={};
    env->GetShortArrayRegion(src,0,n,samples);
    encoder->encode(samples,packet);
    auto data=env->NewByteArray(bytes);
    if(data)env->SetByteArrayRegion(data,0,bytes,reinterpret_cast<jbyte*>(packet));
    return data;
}
