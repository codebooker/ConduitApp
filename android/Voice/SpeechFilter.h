#pragma once
#include <algorithm>
#include <cmath>
#include "VoiceEQ.h"

// One instance per microphone stream. The input is mono PCM16 at 16 kHz.
// Frame length is fixed by the caller's protocol (20, 40, or 60 ms).
struct SpeechFilter {
    // The microphone worker sets this only for the lifetime of one PTT or preview.
    // Each new encoder snapshots it. Concurrent workers keep their own value.
    inline static thread_local double nextTrim=1;
    inline static thread_local int nextProfile=0;
    VoiceEQ eq{nextProfile};
    double measuredPeak=0;
    const double trim=nextTrim;
    double fir[65]{},hist[65]{},hp=0,previous=0,gain=1;
    int pos=0;
    SpeechFilter(){
        double sum=0;
        for(int i=-32;i<=32;i++){
            double x=M_PI*i;
            fir[i+32]=(i?sin(.425*x)/x:.425)*(.42+.5*cos(x/32)+.08*cos(x/16));
            sum+=fir[i+32];
        }
        for(double& f:fir)f/=sum;
    }
    enum class Ramp { Normal, M17Low, None };
    void process(const short* src,int count,short* speech,Ramp policy=Ramp::Normal){
        double pcm[480]={},power=0,peak=0;
        for(int i=0;i<count;i++){
            hp=.955*hp+src[i]-previous;previous=src[i];
            hist[pos]=hp;pos=(pos+1)%65;
            if(i&1){
                double y=0;
                for(int j=0;j<65;j++)y+=hist[(pos+j)%65]*fir[j];
                pcm[i/2]=y;power+=y*y;peak=std::max(peak,std::abs(y));
            }
        }
        const double start=gain;
        double rms=sqrt(power/(count/2));
        if(rms>130){
            double target=std::clamp(3200./rms,.4,5.);
            gain+=(target-gain)*(target<gain?.8:.18);
        }
        // Move to the new gain within the 2 ms FIR delay. Finish
        // earlier if retaining the old gain would raise the peak.
        // Codec2 1600 is sensitive to small envelope changes in the
        // opening vowel. Ramp changes of 5 dB or more to keep the
        // previous vowel from jumping at a 40 ms packet boundary.
        constexpr double fiveDb=1.7782794100389228; // 10^(5/20)
        const bool largeStep=std::max(start,gain)>=fiveDb*std::min(start,gain);
        int ramp=(policy==Ramp::Normal||(policy==Ramp::M17Low&&largeStep))?16:0;
        if(gain<start){
            for(int j=0;j<ramp;j++){
                if(std::abs(pcm[j])*start>peak*gain){ramp=j;break;}
            }
        }
        const double step=(gain-start)/std::max(1,ramp);
        for(int j=0;j<count/2;j++){
            const double level=j<ramp?start+j*step:gain;
            double shaped=eq.process(trim*level*pcm[j]);
            measuredPeak=std::max(measuredPeak,std::abs(shaped));
            speech[j]=short(29000*tanh(shaped/29000));
        }
    }
};
