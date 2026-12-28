// Standalone mobile API peer. No Windows JNI, radio or user audio.
#include "MobileVoice.h"
#include "SpeechFilter.h"
#include <fstream>
#include <vector>
#include <iterator>
int main(int argc,char** argv){
    if(argc!=3)return 1;
    std::ifstream in(argv[1],std::ios::binary);
    std::ofstream out(argv[2],std::ios::binary);
    if(!in||!out)return 2;
    for(int db:{0,-12})for(int words:{1,3,4,5}){
        SpeechFilter::nextTrim=std::pow(10.,db/20.);
        SpeechFilter filter;
        auto half=words==1?nullptr:half_voice_encoder_new();
        auto star=words==1?star_voice_encoder_new():nullptr;
        void* decoder=conduit_r2_rx_init(words==1?1:2);
        if((!half&&!star)||!decoder)return 3;
        in.clear();in.seekg(0);
        for(int packet=0;packet<60/words;packet++){
            int16_t mic[1600],pcm[800],decoded[800];
            uint8_t bytes[245]{};
            if(!in.read((char*)mic,words*640))return 4;
            int width=words<=3?9:49;
            if(words<=3)filter.process(mic,words*320,pcm);
            for(int i=0;i<words;i++){
                auto data=bytes+i*width;
                auto frame=pcm+160*i;
                if(words>3)filter.process(mic+320*i,320,frame);
                if(star)star_voice_encode(star,frame,data);
                else{
                    uint8_t bits[49];
                    half_voice_encode(half,frame,bits);
                    if(width==9)half_voice_pack(bits,data);
                    else std::memcpy(data,bits,49);
                }
                conduit_r2_rx_frame(decoder,data,width,decoded+160*i);
            }
            out.write((char*)bytes,words*width);
            out.write((char*)decoded,words*320);
        }
        if(star)star_voice_encoder_free(star);
        if(half)half_voice_encoder_free(half);
        conduit_r2_rx_drop(decoder);
    }
    return out.good()?0:5;
}
