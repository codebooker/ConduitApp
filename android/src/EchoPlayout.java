package local.relay.voice;

/** A burst from one peer. Direct UDP can hold the opener for 40 ms.
 * Hold packets ahead of a hole for at most
 * 80 ms each. Drain on the receive timer even if no further packet arrives. */
final class EchoPlayout {
    interface Sink {void voice(EchoVoice frame,int missing);}
    private static final int WINDOW=3;
    private final EchoVoice[] pending=new EchoVoice[WINDOW];
    private final long[] due=new long[WINDOW];
    private int next=-1,count;
    private int expectedOpening=-1;
    private EchoVoice opening;
    private long openingDue;
    private void flushOpening(){
        if(opening==null)return;
        EchoVoice first=opening;
        opening=null;
        emit(first);
    }
    private final Sink sink;
    EchoPlayout(Sink sink){this.sink=sink;}
    private int distance(EchoVoice packet){return (packet.sequence-next)&65535;}
    private void emit(EchoVoice packet){
        int missing=next<0?0:distance(packet);
        next=(packet.sequence+1)&65535;
        sink.voice(packet,missing);
    }
    // Pending entries are sorted by forward distance, including across wrap.
    private void flushFirst(){
        EchoVoice packet=pending[0];
        --count;
        System.arraycopy(pending,1,pending,0,count);
        System.arraycopy(due,1,due,0,count);
        pending[count]=null;
        emit(packet);
    }
    long deadline(){
        long earliest=opening==null?Long.MAX_VALUE:openingDue;
        for(int i=0;i<count;i++)earliest=Math.min(earliest,due[i]);
        return earliest;
    }
    void drain(long now){
        if(opening!=null&&now>=openingDue)flushOpening();
        // A later sequence can have an earlier deadline. Deliver all its
        // predecessors first without extending their original wait.
        while(count>0&&(pending[0].sequence==next||now>=deadline()))flushFirst();
    }
    // A reader may wake with both the timer and the missing packet ready.
    // Only the exact next sequence can repair a still unplayed hole.
    boolean gapDue(long now){return opening!=null?now>=openingDue:count>0&&now>=deadline();}
    // Merge a bounded Direct batch with expired holes in sequence order.
    // Leave packets beyond the due range for normal duplicate and timer checks.
    boolean repairDue(EchoVoice[] batch,long now){
        // The selector can deliver the first packet together with the
        // opening timer. Use only its immediate predecessor before GSM
        // decoding starts. A previous timer tick already cleared opening.
        if(opening!=null){
            if(now<openingDue)return false;
            for(int i=0;i<batch.length;i++){
                if(batch[i]==null||batch[i].sequence!=((opening.sequence-1)&65535))continue;
                emit(batch[i]);
                batch[i]=null;
                flushOpening();
                return true;
            }
            return false;
        }
        boolean repaired=false;
        while(count>0&&(pending[0].sequence==next||gapDue(now))){
            int best=-1,limit=distance(pending[0]);
            for(int i=0;i<batch.length;i++){
                if(batch[i]!=null&&distance(batch[i])<limit){
                    best=i;
                    limit=distance(batch[i]);
                }
            }
            if(best<0)flushFirst();
            else{
                emit(batch[best]);
                batch[best]=null;
                repaired=true;
            }
        }
        return repaired;
    }
    boolean repairGap(EchoVoice packet,long now){
        if(count==0||packet==null||packet.sequence!=next)return false;
        emit(packet);
        drain(now);
        return true;
    }
    boolean accept(EchoVoice packet,long now){return accept(packet,now,false);}
    boolean accept(EchoVoice packet,long now,boolean direct){
        drain(now);
        if(packet==null)return false;
        if(opening!=null){
            int step=(packet.sequence-opening.sequence)&65535;
            // Accept only the immediate predecessor. A duplicate or stale
            // packet cannot move the deadline or extend the burst.
            if(step==65535){emit(packet);flushOpening();return true;}
            if(step==0||step>=32768)return false;
            flushOpening();
        }
        if(next<0){
            if(direct&&packet.sequence!=expectedOpening){opening=packet;openingDue=now+40;}
            else emit(packet);
            return true;
        }
        int delta=distance(packet);
        if(delta>=32768)return false;
        while(delta>WINDOW&&count>0){
            flushFirst();
            drain(now);
            delta=distance(packet);
        }
        if(delta==0||delta>WINDOW){
            emit(packet);
            drain(now);
            return true;
        }
        int i=0;
        while(i<count&&distance(pending[i])<delta)i++;
        if(i<count&&pending[i].sequence==packet.sequence)return false;
        // Each distance 1..WINDOW can occupy at most one slot.
        System.arraycopy(pending,i,pending,i+1,count-i);
        System.arraycopy(due,i,due,i+1,count-i);
        pending[i]=packet;due[i]=now+80;count++;
        return true;
    }
    void reset(){
        expectedOpening=-1;opening=null;
        while(count>0)pending[--count]=null;
        next=-1;
    }
    void end(){
        flushOpening();
        while(count>0)flushFirst();
        // Normal consecutive bursts can play immediately. Do not prepend
        // a late duplicate of the preceding burst's final packet.
        expectedOpening=next;
        next=-1;
    }
}
