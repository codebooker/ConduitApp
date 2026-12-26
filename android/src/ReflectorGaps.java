package local.relay.voice;

/** Network-thread only. Preserve the place of a missing voice block until
 * the audio worker consumes it. A token is unique even across counter wraps,
 * caller changes and reconnects. Never retain the voice itself here. */
final class ReflectorGaps {
    private final byte[][] tokens=new byte[4][];
    private final int[] sequence=new int[4];
    private final long[] expires=new long[4];
    private final int mask;
    ReflectorGaps(int mask){this.mask=mask;}

    void before(Master.Listener sink,int next,int missing,long now){
        before(sink,next,missing,now,Long.MIN_VALUE);
    }
    void before(Master.Listener sink,int next,int missing,long now,long arrived){
        before(sink,next,missing,now,0,false,arrived);
    }
    void before(Master.Listener sink,int next,int missing,long now,int source,boolean dmr){
        before(sink,next,missing,now,source,dmr,Long.MIN_VALUE);
    }
    void before(Master.Listener sink,int next,int missing,long now,int source,boolean dmr,long arrived){
        // Invalidate a slot on every advance, even across a large jump.
        for(int i=0;i<=Math.min(missing,3);i++)tokens[(next-i)&3]=null;
        for(int i=Math.min(missing,3);i>0;i--){
            byte[] marker=new byte[0];
            if(missing<=3){
                int slot=(next-i)&3;
                tokens[slot]=marker;
                sequence[slot]=(next-i)&mask;
                expires[slot]=now+300;
            }
            if(dmr)sink.dmrAudio(source,marker,Master.Listener.DMR_GAP,arrived);
            // The missing block is only as fresh as the packet revealing the gap.
            else sink.reflectorAudio(marker,0,arrived);
        }
    }
    void late(Master.Listener sink,int number,byte[] speech,long now){
        int slot=number&3;
        byte[] marker=tokens[slot];
        if(marker==null||sequence[slot]!=number)return;
        tokens[slot]=null;
        if(now<expires[slot])sink.repairVoice(marker,speech);
    }
    void clear(){java.util.Arrays.fill(tokens,null);}
}
