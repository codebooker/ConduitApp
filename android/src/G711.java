package local.relay.voice;

/** ITU G.711, linear PCM at 8 kHz. Values are IAX2 codec masks. */
enum G711 {
    ULAW(4),ALAW(8);
    final int mask;
    G711(int mask){this.mask=mask;}
    static G711 forMask(int mask){return mask==4?ULAW:mask==8?ALAW:null;}
    byte pack(short sample){
        if(this==ULAW){
            int x=Math.min(8191,Math.abs(sample>>2)+33);
            int segment=26-Integer.numberOfLeadingZeros(x);
            return (byte)((sample<0?0x7f:0xff)^((segment<<4)|(x>>(segment+1)&15)));
        }
        int x=sample<0?~(sample>>3):sample>>3;
        int segment=Math.max(0,27-Integer.numberOfLeadingZeros(x));
        return (byte)((sample<0?0x55:0xd5)^((segment<<4)|(x>>Math.max(1,segment)&15)));
    }
    short unpack(byte value){
        int b=(value^(this==ULAW?0xff:0x55))&255,segment=b>>4&7,q=b&15;
        if(this==ULAW){
            int x=(((q<<3)+132)<<segment)-132;
            return (short)(b>=128?-x:x);
        }
        int x=segment==0?(q<<4)+8:((q<<4)+264)<<(segment-1);
        return (short)(b>=128?x:-x);
    }
    byte[] encode(short[] pcm){
        byte[] out=new byte[pcm.length];
        for(int i=0;i<pcm.length;i++)out[i]=pack(pcm[i]);
        return out;
    }
    short[] decode(byte[] data){
        short[] out=new short[data.length];
        for(int i=0;i<data.length;i++)out[i]=unpack(data[i]);
        return out;
    }
}
