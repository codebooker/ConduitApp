#include "MobileVoice.h"
#include <cmath>
#include <chrono>
#include <algorithm>
#include <cstdio>
#include <vector>
using namespace std::chrono;
int main(){
 auto de=star_voice_encoder_new();auto dd=star_voice_decoder_new();
 auto me=half_voice_encoder_new();auto md=half_voice_decoder_new();
 if(!de||!dd||!me||!md)return 1;
 for(int mode=0;mode<2;mode++){
   int16_t pcm[160],out[160];uint8_t packet[9],bits[49];
   std::vector<double> ms;
   double sum=0;
   for(int j=0;j<550;j++){
     for(int i=0;i<160;i++){
       double a=6.2831853*(j*160+i)/8000.;
       pcm[i]=8000*sin(140*a+3*sin(2*a))+4000*sin(420*a)+2000*sin(1260*a);
     }
     auto t=steady_clock::now();
     if(mode){half_voice_encode(me,pcm,bits);half_voice_pack(bits,packet);half_voice_decode_packed(md,packet,out);}
     else{star_voice_encode(de,pcm,packet);star_voice_decode(dd,packet,out);}
     if(j>=50)ms.push_back(duration<double,std::milli>(steady_clock::now()-t).count());
     for(auto v:out)sum+=double(v)*v;
   }
   std::sort(ms.begin(),ms.end());
   printf("%s encode+decode per 20ms, median %.3f ms, p95 %.3f ms, max %.3f ms, RMS %.0f\n",mode?"DMR":"D-STAR",ms[250],ms[475],ms.back(),sqrt(sum/88000));
   if(sum==0)return 2;
 }
 star_voice_encoder_free(de);star_voice_decoder_free(dd);half_voice_encoder_free(me);half_voice_decoder_free(md);
}
