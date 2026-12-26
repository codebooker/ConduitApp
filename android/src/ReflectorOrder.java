package local.relay.voice;

import java.util.ArrayList;

/** Per-call ordering after caller and mode validation. Every queued packet
 * keeps its original deadline across unrelated gaps and duplicates. */
abstract class ReflectorOrder<F> {
    // Save only the call guard on each packet, never the screen or service.
    // A normal owner change leaves the original guard valid. If a call is
    // still active the listener must see speech to check for missed hangups.
    interface Playback {
        default java.util.function.BooleanSupplier radioPlaybackGuard(){return null;}
        default boolean retiredAudio(java.util.function.BooleanSupplier guard){
            return guard!=null&&!guard.getAsBoolean()&&guard!=radioPlaybackGuard();
        }
    }
    // Ordered voice may confirm an M17 or Fusion route, but a packet
    // already queued at wake has no trustworthy arrival time.
    interface VoiceSink extends Playback {
        default long confirmationTime(long now){return now;}
    }
    // Several brief calls can end before a delayed datagram arrives.
    // Retain only their identities, never the voice frames.
    static final class Retired<K> {
        private final java.util.LinkedHashMap<K,Long> until=new java.util.LinkedHashMap<>();
        private final int duration;
        Retired(int duration){this.duration=duration;}
        void remember(K key,long now){
            until.remove(key);
            if(until.size()>=16)until.remove(until.keySet().iterator().next());
            until.put(key,now+duration);
        }
        boolean contains(K key,long now){
            Long limit=until.get(key);
            if(limit==null)return false;
            if(now<limit)return true;
            until.remove(key);return false;
        }
        void forget(K key){until.remove(key);}
    }
    static final int WINDOW=4;
    private static final int MAX_AUDIO_AGE_MS=1200;
    // A late END may release a complete reply after a scheduler stall.
    // A wholly expired reply must not acquire a new idle deadline.
    final boolean freshReply(F[] frames,long[] arrived,long now){
        for(int i=0;i<frames.length;i++)if(frames[i]!=null){
            if(now-arrived[i]<MAX_AUDIO_AGE_MS)return true;
            if(terminal(frames[i]))break;
        }
        return false;
    }
    private final int mask,delay;
    private int openingBase,openingLimit;
    F current;
    long last;
    private static final class Held<T> {
        final T frame;
        final long due,received;
        Held(T frame,long due,long received){this.frame=frame;this.due=due;this.received=received;}
    }
    private final ArrayList<Held<F>> pending=new ArrayList<>(WINDOW);

    ReflectorOrder(int mask,int delay){this.mask=mask;this.delay=delay;}
    abstract int sequence(F frame);
    abstract boolean terminal(F frame);
    abstract void deliver(F frame,int missing,long now,boolean fresh);
    abstract void closed(F frame,long now);

    final int pendingCount(){return pending.size();}
    final F opening(){return current==null&&!pending.isEmpty()?pending.get(0).frame:null;}
    final void holdOpening(F f,long now){
        holdOpening(f,now,sequence(f)-1,WINDOW-1);
    }
    final void holdOpening(F f,long now,int expected,int ahead){
        holdOpening(f,now,expected,ahead,now);
    }
    final void holdOpening(F f,long now,int expected,int ahead,long received){
        // Stay anchored to the first expected sequence even as earlier frames
        // are inserted ahead of the original arrival.
        openingBase=expected-1;openingLimit=ahead+1;
        last=now;pending.add(new Held<>(f,now+delay,received));
    }
    void end(long now){
        pending.clear();
        F old=current;
        current=null;
        if(old!=null)closed(old,now);
    }
    private long due(){
        long time=Long.MAX_VALUE;
        for(int i=0;i<pending.size();i++)time=Math.min(time,pending.get(i).due);
        return time;
    }
    // A timeout or control packet can win the selector race while the
    // missing voice packet is already queued. Try once without waiting.
    // Even a stream of unrelated packets must not postpone playout.
    private long probedDue=Long.MIN_VALUE;
    final int queuedRepair(ReflectorPeer socket,byte[] buffer,long now)throws java.io.IOException{
        if(pending.isEmpty())return -1;
        long at=due();
        if(now<at||now-at>=delay||at==probedDue)return -1;
        probedDue=at;
        return socket.readNow(buffer);
    }
    long waitMillis(long now){
        if(current==null&&pending.isEmpty())return Long.MAX_VALUE;
        return Math.max(1,(pending.isEmpty()?last+1000:due())-now);
    }
    void expire(long now){
        while(!pending.isEmpty()&&now>=due())advance(now);
        if(current!=null&&now-last>=1000)end(now);
    }
    // The socket can return any part of a gap on the same turn as the
    // timer. Until playback begins, measure from the expected opening
    // even if its first packet never arrives. A lone end proves no speech.
    final boolean fillsOpening(F frame,long now){
        F first=opening();
        // Matching earlier speech can also confirm a terminal-first opening.
        return first!=null&&fillsHole(frame,now,openingBase);
    }
    final boolean fillsGap(F frame,long now){
        return current!=null&&fillsHole(frame,now,sequence(current));
    }
    private boolean fillsHole(F frame,long now,int base){
        if(pending.isEmpty()||terminal(frame))return false;
        long late=now-due();
        if(late<0||late>=delay)return false;
        int delta=(sequence(frame)-base)&mask;
        if(delta==0)return false;
        for(Held<F> held:pending){
            int ahead=(sequence(held.frame)-base)&mask;
            if(delta<=ahead)return delta<ahead; // Equal means a duplicate.
        }
        return false;
    }
    final boolean ending(){
        return !pending.isEmpty()&&terminal(pending.get(pending.size()-1).frame);
    }
    // A socket read can return the missing speech on the same turn that
    // END becomes due. Merge it before retiring the validated caller.
    // Never extend the timer, reopen a completed call or revive stale audio.
    final boolean recoverFinal(F frame,long now){
        if(current==null||!ending()||terminal(frame))return false;
        Held<F> end=pending.get(pending.size()-1);
        long late=now-end.due;
        int delta=step(frame);
        if(late<0||late>=delay||delta==0||delta>=step(end.frame))return false;
        acceptOrdered(frame,now);
        expire(now);
        return true;
    }
    final void finish(long now){
        if(ending())while(!pending.isEmpty())advance(now);
        end(now);
    }
    private int step(F f){return (sequence(f)-sequence(current))&mask;}
    private void emit(F f,long now,long received){
        int gap=current==null?0:step(f)-1;
        current=f;
        // An expired final packet still ends its call. Suppress only the
        // speech and its gap repair, including time spent behind a handoff.
        deliver(f,gap,now,now-received<MAX_AUDIO_AGE_MS);
    }
    private void contiguous(long now){
        while(current!=null&&!pending.isEmpty()&&step(pending.get(0).frame)==1){
            Held<F> next=pending.remove(0);
            emit(next.frame,now,next.received);
        }
    }
    // Close the first gap only. A later gap can still be filled on time.
    private void advance(long now){
        Held<F> next=pending.remove(0);
        if(current==null&&terminal(next.frame)){pending.clear();return;}
        emit(next.frame,now,next.received);contiguous(now);
    }
    final void acceptOrdered(F f,long now){acceptOrdered(f,now,now);}
    final void acceptOrdered(F f,long now,long received){
        if(current==null&&pending.isEmpty()){
            last=now;emit(f,now,received);return;
        }
        int base=current==null?openingBase:sequence(current);
        int delta=(sequence(f)-base)&mask;
        if(delta==0||delta>mask/2)return;
        if(delta==1){
            if(current==null&&terminal(f))return;
            last=now;emit(f,now,received);contiguous(now);return;
        }
        if(delta>(current==null?openingLimit:WINDOW)){
            if(!pending.isEmpty()){
                if(ending())return;
                advance(now);
                if(current!=null)acceptOrdered(f,now,received);
                return;
            }
            last=now;emit(f,now,received);return;
        }
        int at=0;
        while(at<pending.size()){
            F next=pending.get(at).frame;
            int ahead=(sequence(next)-base)&mask;
            if(delta==ahead)return;
            if(delta<ahead)break;
            if(terminal(next))return;
            at++;
        }
        if(terminal(f))pending.subList(at,pending.size()).clear();
        pending.add(at,new Held<>(f,received+delay,received));last=now;
    }
}
