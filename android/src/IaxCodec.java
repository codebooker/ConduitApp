package local.relay.voice;

/** Negotiation has no shared predictor state. Each call owns its GSM histories. */
enum IaxCodec {
    ULAW(4,G711.ULAW),ALAW(8,G711.ALAW),GSM(2,null);
    final int mask;
    final G711 law;
    IaxCodec(int mask,G711 law){this.mask=mask;this.law=law;}
    static IaxCodec forMask(int mask){return mask==2?GSM:mask==4?ULAW:mask==8?ALAW:null;}

    /** RFC 5456 permits either 33-byte GSM frames or pairs packed as WAV49.
     * Normalize complete packets before advancing the GSM predictor. */
    static boolean validGsm(byte[] input){
        if(input==null||input.length==0||input.length>198)return false;
        if(input.length%33!=0)return input.length%65==0;
        for(int i=0;i<input.length;i+=33)if((input[i]&240)!=208)return false;
        return true;
    }
    static byte[] normalize(byte[] input){
        if(!validGsm(input))return null;
        if(input.length%33==0)return input;
        int frames=input.length/65*2;
        byte[] output=new byte[frames*33];
        int source=0;
        for(int f=0;f<frames;f++){
            output[f*33]=(byte)208;
            int dest=f*264+4;
            for(int field=0;field<76;field++){
                int bits=field<8?LAR[field]:SUB[(field-8)%17];
                for(int bit=0;bit<bits;bit++,source++){
                    int pos=dest+bits-1-bit;
                    output[pos>>>3]|=((input[source>>>3]>>>(source&7))&1)<<(7-(pos&7));
                }
                dest+=bits;
            }
        }
        return output;
    }
    private static final int[] LAR={6,6,5,5,4,4,3,3};
    private static final int[] SUB={7,2,2,6,3,3,3,3,3,3,3,3,3,3,3,3,3};
}
