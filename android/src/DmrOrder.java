package local.relay.voice;

import java.util.Arrays;
import java.util.function.BooleanSupplier;

/** One receiver thread. Four positions from the last delivered burst.
 * Homebrew uses eight-bit sequence numbers, Rewind uses all 32 bits.
 * Each queued packet retains its arrival deadline, even across a second gap. */
final class DmrOrder {
    interface Sink {void emit(byte[] voice,long now);}
    private static final byte[] END=new byte[0];
    private final byte[][] slots=new byte[4][];
    private final BooleanSupplier[] guards=new BooleanSupplier[4];
    private final long[] deadlines=new long[4];
    private final long[] arrivals=new long[4];
    private final Sink sink;
    private final int mask;
    private int last,size;
    int skipped;
    DmrOrder(int mask,Sink sink){this.mask=mask;this.sink=sink;}
    int distance(int serial){return (serial-last)&mask;}
    boolean pending(){return size!=0;}
    // A packet already returned by the socket can race the gap timer.
    // Insert speech into any existing hole before expiring the queue,
    // even if an earlier burst is still missing. Never extend the queue
    // past a due packet or terminator here. offer() keeps its deadline.
    boolean fillsDue(int serial,long now){
        int d=distance(serial);
        return d>0&&d<size&&slots[d-1]==null&&now>=due();
    }
    boolean ending(){return pending()&&slots[size-1]==END;}
    boolean afterEnd(int serial){return ending()&&distance(serial)>size;}
    boolean acceptsVoice(int serial){
        int d=distance(serial);
        return d>0&&!afterEnd(serial)&&(d>size||slots[d-1]==null);
    }
    long due(){
        long due=Long.MAX_VALUE;
        for(int i=0;i<size;i++)if(slots[i]!=null)due=Math.min(due,deadlines[i]);
        return due;
    }
    // A DMR burst is 60 ms. Keep the existing 120 ms concealment cap.
    // Only short, fully represented holes can be repaired unambiguously.
    private ReflectorGaps gaps;
    private BooleanSupplier deliveryGuard;
    private long deliveryAt=Long.MIN_VALUE;
    private void emit(byte[] voice,long now,BooleanSupplier guard,long received){
        deliveryGuard=guard;deliveryAt=received;
        try{sink.emit(voice,now);}finally{deliveryGuard=null;deliveryAt=Long.MIN_VALUE;}
    }
    void deliver(Master.Listener listener,int source,byte[] payload,int missing,long now){
        // Advance protocol state even for a retired burst, so a duplicate
        // cannot restart the stream. The current guard still goes through
        // normal call handling to detect an unreported hangup.
        if(listener.retiredAudio(deliveryGuard)||EchoPeer.stale(now,deliveryAt)){
            if(gaps!=null)gaps.clear();
            return;
        }
        if(listener.dmrMarkers()){
            if(missing>0&&missing<=2){
                if(gaps==null)gaps=new ReflectorGaps(mask);
                gaps.before(listener,last,missing,now,source,true,deliveryAt);
                missing=0;
            }else if(gaps!=null){
                if(missing>2)gaps.clear();
                else gaps.before(listener,last,0,now,source,true,deliveryAt);
            }
        }
        listener.dmrAudio(source,payload,missing,deliveryAt);
    }
    void late(Master.Listener listener,int serial,byte[] speech,long now){
        if(gaps!=null)gaps.late(listener,serial,speech,now);
    }
    void clear(){
        Arrays.fill(slots,null);Arrays.fill(guards,null);size=0;
        if(gaps!=null)gaps.clear();
    }
    void start(int serial){clear();last=serial;}
    private void advance(long now){
        int n=0;
        while(slots[n]==null)n++;
        byte[] packet=slots[n++];
        BooleanSupplier guard=guards[n-1];
        long received=arrivals[n-1];
        last=(last+n)&mask;size-=n;
        System.arraycopy(guards,n,guards,0,size);
        Arrays.fill(guards,size,guards.length,null);
        System.arraycopy(slots,n,slots,0,size);
        System.arraycopy(deadlines,n,deadlines,0,size);
        System.arraycopy(arrivals,n,arrivals,0,size);
        Arrays.fill(slots,size,slots.length,null);
        skipped=n-1;
        emit(packet==END?null:packet,now,guard,received);
    }
    void expire(long now){
        while(pending()&&(slots[0]!=null||now>=due()))advance(now);
    }
    void flush(long now){while(pending())advance(now);}
    // Null denotes the terminator. Never admit speech beyond a queued end.
    boolean offer(int serial,byte[] voice,long now){return offer(serial,voice,now,null);}
    boolean offer(int serial,byte[] voice,long now,BooleanSupplier guard){
        return offer(serial,voice,now,guard,now);
    }
    boolean offer(int serial,byte[] voice,long now,BooleanSupplier guard,long received){
        int d=distance(serial);
        if(d<=0||afterEnd(serial))return false;
        while(d>slots.length&&pending()){
            advance(now);expire(now);
            d=distance(serial);
        }
        if(!pending()&&(d==1||d>slots.length)){
            skipped=d-1;last=serial;
            emit(voice,now,guard,received);
            return true;
        }
        if(slots[d-1]!=null||voice==null&&d<size)return false;
        slots[d-1]=voice==null?END:voice.clone();
        guards[d-1]=guard;
        arrivals[d-1]=received;
        deadlines[d-1]=now+Master.BURST_WAIT;
        size=Math.max(size,d);
        expire(now);
        return true;
    }
}
