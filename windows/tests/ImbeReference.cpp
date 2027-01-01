// Independent, test-only peer. Never linked into relay.dll.
#include "P25Wire.h"
#include <cmath>
#include <cstdlib>
#include <cstdio>
int main(int argc,char** argv){
    if(argc!=4)return 1;
    int hz=std::atoi(argv[1]);
    FILE *in=fopen(argv[2],"rb"),*out=fopen(argv[3],"wb");
    if(!in||!out)return 2;
    imbe_vocoder_impl tx,rx;
    double energy=0,error=0;
    int16_t decoded[16000]{};
    int lag=int(std::round(8000./hz));
    for(int frame=0;frame<100;frame++){
        uint8_t word[11]{};
        int16_t pcm[160];
        if(fread(word,1,11,in)!=11)return 3;
        p25wire::expand(rx,decoded+160*frame,word);
        for(int j=0;j<160;j++){
            int i=160*frame+j;
            double a=6.283185307179586*hz*i/8000.;
            pcm[j]=int16_t(8000*(sin(a)+.45*sin(2*a)+.25*sin(3*a)));
            if(i>=3200){
                double x=decoded[i],d=x-decoded[i-lag];
                energy+=x*x;error+=d*d;
            }
        }
        p25wire::compress(tx,pcm,word);
        if(fwrite(word,1,11,out)!=11)return 4;
    }
    fclose(out);fclose(in);
    printf("TX23 to reference %d Hz, normalized periodic error %.3f\n",hz,error/energy);
    return energy>1e7&&error<energy*.4?0:5;
}
