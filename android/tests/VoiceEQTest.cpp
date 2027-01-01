#include "../Voice/VoiceEQ.h"
#include <cassert>
#include <cstdio>
int main(){
    const int first[]={100,500,1600}, step[]={25,50,50}, last[]={24,32,40};
    for(int band=0;band<3;band++){
        for(int n=0;n<=last[band];n++){
            for(int db:{-6,6}){
                const int hz=first[band]+step[band]*n;
                const int bits=((db&15)<<(4*band))|((n+1)<<(13+6*band));
                VoiceEQ eq(bits),guard(bits|4096);
                double input=0,output=0;
                for(int i=0;i<1600;i++){
                    double x=sin(3.14159265358979323846*hz*i/4000.);
                    double y=eq.process(x);
                    assert(std::abs(guard.process(x*32000.))<=5827.000001);
                    if(i>=800){input+=x*x;output+=y*y;}
                }
                assert(std::abs(10*log10(output/input)-db)<0.01);
            }
        }
    }
    VoiceEQ legacy(0x32c),defaults(0x32c|(9<<13)|(13<<19)|(21<<25));
    for(int i=0;i<1600;i++){
        double x=sin(i*.25);
        assert(legacy.process(x)==defaults.process(x));
    }
    puts("PASS all EQ centers, boost, cut, protection and legacy response");
}
