#include "whisper.h"
#include <algorithm>
#include <fstream>
#include <string>
#include <vector>
#include <memory>
static std::string speech(const char *model,const char *pcm,int rate,size_t length=0){
    std::ifstream file(pcm,std::ios::binary|std::ios::ate);
    if(!file||file.tellg()<rate/2||file.tellg()>16000*2*181)return "";
    auto count=size_t(file.tellg())/2;
    std::vector<short> raw(count);file.seekg(0);
    if(!file.read(reinterpret_cast<char*>(raw.data()),count*2))return "";
    std::vector<float> data;data.reserve(count*2);
    for(size_t i=0;i<count;i++){
        data.push_back(raw[i]/32768.f);
        if(rate==8000)data.push_back((raw[i]+raw[std::min(i+1,count-1)])/65536.f);
    }
    auto cp=whisper_context_default_params();cp.use_gpu=false;
    std::unique_ptr<whisper_context,decltype(&whisper_free)> ctx(length
        ? whisper_init_from_buffer_with_params(const_cast<char*>(model),length,cp)
        : whisper_init_from_file_with_params(model,cp),whisper_free);
    if(!ctx)return "";
    auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads=3;p.no_context=true;p.language="en";p.no_timestamps=true;
    p.print_realtime=false;p.print_progress=false;p.print_timestamps=false;p.print_special=false;
    p.temperature_inc=0;p.greedy.best_of=1;p.suppress_nst=true;
    if(whisper_full(ctx.get(),p,data.data(),data.size()))return "";
    std::string out;
    for(int i=0;i<whisper_full_n_segments(ctx.get());++i)out+=whisper_full_get_segment_text(ctx.get(),i);
    return out;
}
#ifdef RELAY_CHECK
int main(int argc,char** argv){if(argc!=3)return 2;auto r=speech(argv[1],argv[2],16000);puts(r.c_str());return r.empty();}
#else
#include <jni.h>
extern "C" JNIEXPORT jbyteArray JNICALL Java_local_relay_voice_Journal_words(JNIEnv *env,jclass,jobject model,jstring file,jint rate){
#ifdef CONDUIT_VERIFIED_BUFFER
    if(!model||!file)return nullptr;
    auto length=env->GetDirectBufferCapacity(model);
    auto m=static_cast<const char*>(env->GetDirectBufferAddress(model));
    if(!m||length<=0)return nullptr;
    auto f=env->GetStringUTFChars(file,nullptr);
    if(!f)return nullptr;
    std::string r;
    try{r=speech(m,f,rate,size_t(length));}catch(...){}
    env->ReleaseStringUTFChars(file,f);
#else
    const char *m=env->GetStringUTFChars(static_cast<jstring>(model),nullptr),*f=env->GetStringUTFChars(file,nullptr);
    std::string r;
    try{r=speech(m,f,rate);}catch(...){}
    env->ReleaseStringUTFChars(static_cast<jstring>(model),m);env->ReleaseStringUTFChars(file,f);
#endif
    auto result=env->NewByteArray(r.size());
    if(result)env->SetByteArrayRegion(result,0,r.size(),reinterpret_cast<const jbyte*>(r.data()));
    return result;
}
#endif
