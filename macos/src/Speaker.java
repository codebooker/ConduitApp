package local.relay.voice;

/** Playback only. Unity is a bit-exact bypass. Keep stored comparisons untouched. */
final class Speaker {
    static final int[] DB={0,6,9,12,18};
    static final int DEFAULT=2;
    static short[] voice(short[] pcm,boolean device,int level){
        if(!device||level<=0||level>=DB.length)return pcm;
        double scale=Math.pow(10,DB[level]/20.0);
        short[] out=new short[pcm.length];
        for(int i=0;i<pcm.length;i++){
            double x=pcm[i]*scale;
            double magnitude=Math.abs(x);
            // Linear to the knee, then smooth compression up to 31000.
            if(magnitude>20000)x=Math.copySign(20000+11000*Math.tanh((magnitude-20000)/11000),x);
            out[i]=(short)Math.round(x);
        }
        return out;
    }
}
