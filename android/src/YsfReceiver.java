package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Classic YSF, one connected UDP peer. Only polls and unlink leave this receiver. */
final class YsfReceiver {
    interface Sink extends ReflectorOrder.VoiceSink {
        boolean running();
        void linked();
        void heartbeat();
        default void activity(){}
        default void opening(int millis){activity();}
        void offline();
        void voice(Ysf.Frame frame,int missing);
        default void lateVoice(Ysf.Frame frame){}
        void end();
        default void end(boolean marker){end();}
    }
    static final class Stream extends ReflectorOrder<Ysf.Frame> {
        final Sink sink;
        private static final int REORDER_MS=85;
        // A second header alone can be a delayed copy. Wait for a fresh
        // opening counter and two packet periods of silence before restarting.
        private long restartUntil=Long.MIN_VALUE;
        private Ysf.Frame firstBurst;
        private boolean deferredHeader;
        private String rekeyCaller;
        private int priorEnd;
        private long rekeyUntil;
        private final Retired<String> retired=new Retired<>(500);
        Stream(Sink sink){super(127,REORDER_MS);this.sink=sink;}
        boolean terminal(Ysf.Frame f){return f.type==Ysf.END;}
        int sequence(Ysf.Frame f){return f.sequence;}
        void closed(Ysf.Frame f,long now){
            firstBurst=null;deferredHeader=false;restartUntil=Long.MIN_VALUE;
            if(terminal(f)&&f.caller.equals(queuedHeader)){
                // The same station has already announced a new call. Fence
                // duplicate tail packets without retiring the new opening.
                rekeyCaller=f.caller;priorEnd=f.sequence;rekeyUntil=now+REORDER_MS;
            }else retired.remember(f.caller,now);
            sink.end(terminal(f));
        }
        // If both boundary packets disappear, the next caller's first
        // two 100 ms blocks can arrive inside the overlap guard. Keep
        // one possible opening, never a mixture of callers.
        private final Ysf.Frame[] reply=new Ysf.Frame[5];
        private final long[] arrived=new long[reply.length];
        private String candidate,queuedHeader;
        private long candidateUntil;
        private boolean thirdConfirmed;
        private boolean confirmed(){return thirdConfirmed||reply[1]!=null&&reply[2]!=null;}
        // Keep a single opening voice packet for one extra packet period.
        // Only matching third-packet speech may use this extension. It
        // never extends the two-packet reorder deadline or wakes the socket.
        private boolean partial(){
            return candidate!=null&&!confirmed()&&reply[3]==null&&reply[4]==null&&
                (reply[1]!=null||reply[2]!=null&&!terminal(reply[2]));
        }
        private void discard(){
            queuedHeader=null;
            if(candidate==null)return;
            java.util.Arrays.fill(reply,null);candidate=null;thirdConfirmed=false;
        }
        @Override void end(long now){
            // closed() needs the announced station until the old END is delivered.
            super.end(now);discard();
        }
        @Override long waitMillis(long now){
            long wait=super.waitMillis(now);
            return confirmed()?Math.min(wait,Math.max(1,last+200-now)):wait;
        }
        @Override void expire(long now){
            super.expire(now);
            if(confirmed()&&now-last>=200)handoff(now);
            else if(queuedHeader==null&&!confirmed()&&now>=candidateUntil+(partial()?100:0))discard();
        }
        private void handoff(long now){
            if(candidate==null||!freshReply(reply,arrived,now)){end(now);return;}
            Ysf.Frame[] frames=reply.clone();
            boolean recovered=thirdConfirmed&&now>=candidateUntil;
            long arrival=candidateUntil-REORDER_MS;
            end(now);
            // Packet two or a short reply's end can overtake packet one.
            // Keep the original deadline, including time behind the old end.
            if(frames[1]==null&&!recovered){
                int first=2;
                while(first<WINDOW&&frames[first]==null)first++;
                holdOpening(frames[first],arrival,1,WINDOW-1,arrived[first]);
                if(!terminal(frames[first]))sink.opening(REORDER_MS);
                frames[first]=null;
            }
            for(Ysf.Frame frame:frames)if(frame!=null){
                // A caller change must not reset the wait for earlier speech.
                acceptOrdered(frame,now,arrived[frame.sequence]);
                if(terminal(frame))break;
            }
        }
        private void consider(Ysf.Frame f,long now){
            int n=f.sequence;
            if(n==0||n>=reply.length||n==1&&terminal(f))return;
            if(candidate==null){
                // While the preceding end waits for its last voice packet,
                // a matching header identifies all four reorder slots.
                // Keep the stricter evidence rule for unannounced callers.
                if(n>2&&!f.caller.equals(queuedHeader)&&!(n==3&&terminal(f)&&ending()))return;
                candidate=f.caller;
                // Allow the next 100 ms block plus the reorder window.
                candidateUntil=now+REORDER_MS+(n==1?100:0);
            }
            if(thirdConfirmed&&n==1&&now>=candidateUntil)return;
            if(candidate.equals(f.caller)&&reply[n]==null){
                reply[n]=f;arrived[n]=now;
            }
        }
        void deliver(Ysf.Frame f,int missing,long now,boolean fresh){
            if(terminal(f)){
                if(queuedHeader!=null||confirmed())handoff(now);
                // A delayed end can fall between the next station's
                // first two packets. Keep the first on its original timer.
                else super.end(now);
            }else{
                if(f.sequence==1)firstBurst=f;
                else if(f.sequence!=2)firstBurst=null;
                if(fresh&&!sink.retiredAudio(f.playbackGuard))sink.voice(f,missing);
            }
        }
        void accept(Ysf.Frame f,long now){
            f.receivedAt=now;
            f.playbackGuard=sink.radioPlaybackGuard();
            f.confirmationTime=sink.confirmationTime(now);
            if(now<rekeyUntil&&f.sequence>WINDOW&&f.caller.equals(rekeyCaller)
                    &&((priorEnd-f.sequence)&127)<=WINDOW){
                expire(now);return;
            }
            boolean fills=f.type==Ysf.VOICE&&fillsOpening(f,now)&&f.caller.equals(opening().caller);
            if(current!=null&&f.type==Ysf.VOICE&&current.caller.equals(f.caller)&&
                    now>restartUntil&&candidate==null&&queuedHeader==null&&fillsGap(f,now)){
                acceptOrdered(f,now);
                expire(now);
                return;
            }
            if(current!=null&&f.type==Ysf.VOICE&&current.caller.equals(f.caller)&&
                    now>restartUntil&&recoverFinal(f,now))return;
            if(!fills)expire(now);
            // Jitter can bring packet three in before the normal pair deadline.
            // Confirm it immediately, but respect the old caller's silence guard.
            if(queuedHeader==null&&partial()){
                long expectedThird=candidateUntil-REORDER_MS+100;
                if(now>=expectedThird-REORDER_MS&&f.type==Ysf.VOICE&&f.sequence==3&&
                        candidate.equals(f.caller)&&
                        !retired.contains(f.caller,now)){
                    consider(f,now);thirdConfirmed=true;
                    if(current==null||now-last>=200)handoff(now);
                    return;
                }
                if(now>=candidateUntil){
                    if(terminal(f)&&retired.contains(f.caller,now))return;
                    // The old caller can end between the pair deadline and
                    // packet three. Keep the candidate on its original clock.
                    if(!terminal(f)||current==null||!current.caller.equals(f.caller))discard();
                }
            }
            if(f.type==Ysf.HEADER){
                // A duplicate header from the preceding caller can trail the new voice.
                // Once an END is queued, the previous station can legitimately
                // key up again. Keep the tail and any already announced reply.
                boolean returning=current!=null&&ending()&&queuedHeader==null;
                if(!returning&&(current!=null||opening()!=null)&&retired.contains(f.caller,now)&&now-last<200)return;
                // An end can overtake the previous station's last voice.
                // Keep its deadline, and only buffer the announced caller.
                // A delayed header following the first voice packet must
                // not flush a short reply still waiting for packet two.
                if(current!=null&&current.caller.equals(f.caller)){
                    if(queuedHeader!=null)return;
                    // Away from wrap, the opening counters cannot belong to
                    // the outstanding tail. Keep both on their own deadlines.
                    if(ending()&&current.sequence>WINDOW&&current.sequence<128-WINDOW){
                        discard();
                        queuedHeader=f.caller;
                        return;
                    }
                    if(ending()&&now-last<REORDER_MS&&firstBurst!=null){
                        deferredHeader=true;
                        return;
                    }
                }
                if(current!=null&&ending()&&!current.caller.equals(f.caller)){
                    if(!f.caller.equals(candidate))discard();
                    queuedHeader=f.caller;
                    retired.forget(f.caller);
                    return;
                }
                if(f.caller.equals(candidate)){
                    retired.forget(f.caller);
                    handoff(now);return;
                }
                discard();
                // No stream ID. A fresh header is the only explicit reset of the counter.
                if(current!=null&&(!current.caller.equals(f.caller)||now-last>=250||ending()))finish(now);
                if(current!=null&&f.sequence==0&&now-last>=100&&restartUntil<now)
                    restartUntil=now+250;
                if(opening()!=null&&!opening().caller.equals(f.caller)){
                    // Retire a superseded opening without announcing a phantom call.
                    retired.remember(opening().caller,now);finish(now);
                }
                retired.forget(f.caller);
                return;
            }
            // Keep the old END deadline unless fresh opening speech
            // distinguishes a new press from a duplicated header.
            if(deferredHeader&&firstBurst!=null&&current!=null&&ending()&&queuedHeader==null&&
                    f.type==Ysf.VOICE&&f.sequence==1&&current.caller.equals(f.caller)){
                if(java.util.Arrays.equals(firstBurst.voice,f.voice))return;
                finish(now);
                retired.forget(f.caller);
            }
            if(current!=null&&current.caller.equals(queuedHeader)&&queuedHeader.equals(f.caller)
                    &&f.sequence>=1&&f.sequence<=WINDOW){
                consider(f,now);return;
            }
            if(retired.contains(f.caller,now))return;
            if(current==null&&candidate!=null){
                if(candidate.equals(f.caller)){
                    consider(f,now);
                    if(confirmed()||reply[3]!=null&&terminal(reply[3])&&(reply[1]!=null||reply[2]!=null)){
                        handoff(now);return;
                    }
                    if(f.sequence==3&&terminal(f))return;
                }
                discard();
            }
            if(opening()!=null&&!opening().caller.equals(f.caller)){
                if(!terminal(opening())||terminal(f))return;
                end(now);
            }
            if(current!=null&&!current.caller.equals(f.caller)){
                if(queuedHeader!=null&&!queuedHeader.equals(f.caller))return;
                if(now-last<200){consider(f,now);return;}
                if(f.caller.equals(candidate)&&(f.sequence==1||f.sequence==2)){
                    consider(f,now);
                    if(confirmed()){handoff(now);return;}
                }
                if(terminal(f))return;
                end(now);
            }
            if(current!=null&&now<=restartUntil&&now-last>=200&&
                    f.type==Ysf.VOICE&&(f.sequence==1||f.sequence==2)){
                finish(now);
                retired.forget(f.caller);
            }
            // A speculative end cannot suppress ordinary later speech.
            if(opening()!=null&&terminal(opening())&&!terminal(f)&&
                    f.sequence>=opening().sequence&&f.sequence-opening().sequence<64)end(now);
            if(current==null&&opening()==null){
                if(f.sequence==2||f.sequence==3&&terminal(f)){
                    holdOpening(f,now,1,WINDOW-1);
                    if(!terminal(f))sink.opening(REORDER_MS);
                    return;
                }
                if(terminal(f))return;
            }
            // A packet behind the cursor can still replace its own unplayed
            // gap. Never let it extend the stream or change caller ordering.
            if(current!=null&&f.type==Ysf.VOICE&&current.caller.equals(f.caller)){
                int behind=(current.sequence-f.sequence)&127;
                if(behind>=1&&behind<=WINDOW){sink.lateVoice(f);return;}
            }
            long before=last;
            Ysf.Frame prior=current;
            acceptOrdered(f,now);
            if(fills)expire(now);
            if(current!=null&&!ending()&&(before!=last||prior!=current))discard();
            if(last!=before)restartUntil=Long.MIN_VALUE;
        }
    }
    final Ysf radio;
    final Sink sink;
    final java.util.function.LongSupplier clock;
    YsfReceiver(Ysf radio,Sink sink){
        this(radio,sink,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }
    YsfReceiver(Ysf radio,Sink sink,java.util.function.LongSupplier clock){
        this.radio=radio;this.sink=sink;this.clock=clock;
    }
    void run(ReflectorPeer socket)throws IOException{
        byte[] b=new byte[156];
        Stream stream=new Stream(sink);
        long seen=clock.getAsLong(),poll=seen;
        boolean linked=false;
        ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
        try{
            while(sink.running()){
                long now=clock.getAsLong();
                int n;
                boolean draining=linked&&now-seen>=30000;
                if(draining){
                    stream.expire(now);
                    n=expiry.next(socket,b,seen,"YSF connection timed out");
                    if(n==0)continue;
                }else{
                    if(!linked&&now-seen>=9000)throw new IOException("YSF reflector did not respond");
                    n=linked?stream.queuedRepair(socket,b,now):
                        now>=poll&&poll!=seen?socket.pendingReply(b):-1;
                }
                if(n<=0){
                    stream.expire(now);
                    if(now>=poll){socket.sendPoll(radio.poll());poll=now+(linked?5000:3000);}
                    long wait=Math.min(poll,seen+(linked?30000:9000))-now;
                    wait=Math.min(wait,stream.waitMillis(now));
                    n=socket.readUntil(b,now+wait,clock);
                }
                if(!sink.running())break;
                if(n<=0)continue;
                now=clock.getAsLong();
                if(!linked&&now-seen>=9000)throw new IOException("YSF reflector did not respond");
                if(n==14&&b[0]=='Y'&&b[1]=='S'&&b[2]=='F'&&b[3]=='P'){
                    if(!linked){
                        socket.checkSetupPath();
                        now=clock.getAsLong();
                        if(now-seen>=9000)throw new IOException("YSF reflector did not respond");
                    }
                    seen=now;
                    if(!linked){linked=true;poll=now+5000;sink.linked();}
                    else sink.heartbeat();
                }else if(linked){
                    Ysf.Frame frame=radio.parse(b,n);
                    // After wake a poll reply can sit behind a burst of DN
                    // speech. Credit up to 16 distinct 100 ms sequence slots
                    // once each. Only a poll can renew the link deadline.
                    if(draining&&frame!=null&&frame.type==Ysf.VOICE)expiry.creditSlot(frame.sequence&15);
                    if(frame!=null)stream.accept(frame,now);
                    // Keep the channel busy on headers and unsupported voice modes too.
                    if(frame!=null&&frame.type==Ysf.HEADER)sink.opening(200);
                    else if(frame==null&&n==155&&b[0]=='Y'&&b[1]=='S'&&b[2]=='F'&&b[3]=='D')sink.activity();
                }
            }
        }finally{
            sink.offline();
            stream.end(clock.getAsLong());
            if(linked)try{socket.send(radio.unlink());}catch(IOException ignored){}
        }
    }
}
