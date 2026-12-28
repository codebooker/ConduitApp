package local.relay.voice;
// IAX pitch concealment from the shared mobile playback path.
final class Incoming { static final class Playback {
        private static int pitch(short[] x){
            double best=.88;
            int period=0;
            for(int lag=20;lag<=100;lag++){
                double dot=0,power=0,left=0,right=0;
                for(int i=100;i<160;i++){
                    double a=x[i],b=x[i-lag];
                    left+=a;right+=b;dot+=a*b;power+=a*a+b*b;
                }
                power-=(left*left+right*right)/60;
                if(power<120*140*140)continue;
                double score=2*(dot-left*right/60)/power-.0005*lag;
                if(score>best){best=score;period=lag;}
            }
            if(period==0)return 0;
            // For low voices the period can extend beyond the comparison
            // window. Do not loop an earlier transient into the gap.
            long tail=0,cycle=0,peak=0;
            for(int i=160-Math.max(60,period);i<160;i++){
                long square=(long)x[i]*x[i];
                if(i>=100)tail+=square;
                if(i>=160-period){cycle+=square;peak=Math.max(peak,square);}
            }
            return cycle*60<=2*tail*period&&peak*60<=16*tail?period:0;
        }
        // Fit the remaining timing error to the slope of the previous cycle.
        // Correct only when a sub-sample shift explains at least half of
        // the mismatch. Keep exact periods and noisy boundaries unchanged.
        private static double refine(short[] x,int period){
            double dot=0,power=0,error=0;
            for(int i=101;i<160;i++){
                int j=i-period;
                double slope=(x[j+1]-x[j-1])*.5,difference=x[j]-x[i];
                dot+=slope*difference;
                power+=slope*slope;
                error+=difference*difference;
            }
            if(power==0||error==0||dot*dot<.5*power*error)return period;
            double offset=dot/power;
            return Math.abs(offset)>.55?period:period+offset;
        }
        // Limit any repeating pitch to 40 ms even on 100 ms Fusion frames.
        // Never repeat a second missing packet. IAX uses the same taper for
        // timestamp gaps before it splits decoded speech into 20 ms chunks.
        static boolean extendPitch(short[] previous,short[] fill){
            int period=pitch(previous);
            if(period==0)return false;
            double exact=refine(previous,period);
            int end=Math.min(320,fill.length)-1;
            int taper=Math.max(end-79,(end+1)/2);
            for(int i=0;i<end;i++){
                int phase=i%period;
                int v=previous[160-period+phase];
                if(exact!=period){
                    // Recompute phase from the start to avoid accumulating
                    // rounding error. Stay within the checked final cycle.
                    double at=Math.max(160-period,Math.min(159,160+i-Math.ceil((i+1)/exact)*exact));
                    int j=Math.min(158,(int)at);
                    v=(int)Math.round(previous[j]+(previous[j+1]-previous[j])*(at-j));
                }
                // Join the gap once. On later cycles correct only the
                // mismatch between adjacent periods, bounded by the old
                // sample range so the join cannot create a higher peak.
                if(phase<4&&(exact==period||i<4)){
                    int last=previous[159],join=last;
                    if(i>=period){
                        int aligned=v+last-previous[159-period];
                        join=Math.max(Math.min(v,last),Math.min(Math.max(v,last),aligned));
                    }
                    v=(v*phase+join*(4-phase))/4;
                }
                fill[i]=(short)(v*Math.min(taper,end-i)/taper);
            }
            return true;
        }
}}
