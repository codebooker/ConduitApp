#pragma once
#include <algorithm>
#include <cmath>

// Stateful 8 kHz peaking sections. Snapshot once per PTT, never at packet edges.
struct VoiceEQ {
    struct Band {
        double b0,b1,b2,a2,z1=0,z2=0;
        void setup(double hz,int db){
            const double w=3.14159265358979323846*hz/4000, a=pow(10.,db/40.), alpha=sin(w)/1.6, d=1+alpha/a;
            b0=(1+alpha*a)/d;b1=-2*cos(w)/d;b2=(1-alpha*a)/d;a2=(1-alpha/a)/d;
        }
        double process(double x){
            double y=b0*x+z1;
            z1=b1*(x-y)+z2;z2=b2*x-a2*y;
            return y;
        }
    } bands[3]{};
    int count=0;
    double reduction=1;
    bool protect;
    explicit VoiceEQ(int profile):protect(profile&4096){
        // SpeechEQ.java stores one-based indices above the peak guard bit.
        constexpr int defaults[]={300,1100,2600}, first[]={100,500,1600};
        constexpr int step[]={25,50,50}, last[]={24,32,40};
        for(int i=0;i<3;i++){
            int db=(profile>>(4*i))&15;
            if(db>7)db-=16;
            const int index=int((unsigned(profile)>>(13+6*i))&63)-1;
            const int hz=index>=0&&index<=last[i]?first[i]+index*step[i]:defaults[i];
            if(db&&abs(db)<=6)bands[count++].setup(hz,db);
        }
    }
    double process(double x){
        for(int i=0;i<count;i++)x=bands[i].process(x);
        if(protect){
            reduction=std::min(reduction+(1-reduction)*.0008,5827./std::max(1.,std::abs(x)));
            x*=reduction;
        }
        return x;
    }
};
