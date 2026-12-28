package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** Single connected UDP peer. Receiver emits only control messages. */
final class M17Receiver {
    interface Sink extends ReflectorOrder.VoiceSink {
        boolean running();
        void linked();
        default void heartbeat(){}
        default void activity(){}
        default boolean acceptingEcho(){return true;}
        default void offline(){}
        void frame(M17.Frame frame,int missing);
        default void lateVoice(M17.Frame frame){}
        void end();
    }
    static final class Stream extends ReflectorOrder<M17.Frame> {
        final Sink sink;
        private final Retired<Long> retired=new Retired<>(1500);
        // M17 uses a 48-bit source and 16-bit stream number.
        private static long identity(M17.Frame f){return (f.source<<16)|(f.stream&65535L);}
        static final int REORDER_MS=55;
        Stream(Sink sink){super(32767,REORDER_MS);this.sink=sink;}
        boolean terminal(M17.Frame f){return f.last;}
        int sequence(M17.Frame f){return f.sequence;}
        void closed(M17.Frame f,long now){retired.remember(identity(f),now);sink.end();}
        void deliver(M17.Frame f,int missing,long now,boolean fresh){
            if(fresh&&!sink.retiredAudio(f.playbackGuard))sink.frame(f,missing);
            if(f.last){
                // Two matching packets can arrive before the old end just
                // as easily as on opposite sides of it. Preserve their deadline.
                if(zeroAfterEnd||confirmed(now-candidateAt<REORDER_MS?2:3))handoff(now);
                else if(candidate!=null&&now-candidateAt<REORDER_MS){
                    // The next caller can overtake this final packet. Close
                    // the old stream, but require a matching follow-up before
                    // allowing a lone speculative packet to reach the sink.
                    super.end(now);
                    afterFinal=true;
                }else end(now);
            }
        }
        boolean same(M17.Frame f,M17.Frame other){
            return other!=null&&other.stream==f.stream&&other.source==f.source;
        }
        // One possible reply during the 200 ms guard. At 40 ms per
        // frame this covers the opening plus a short reorder margin.
        private final M17.Frame[] reply=new M17.Frame[7];
        private final long[] arrived=new long[reply.length];
        private M17.Frame candidate;
        private int count;
        private long candidateAt;
        private boolean afterFinal,zeroAfterEnd,needsEnd;
        // Without packet zero, require three matching packets unless the
        // prior end arrives inside the reorder window. Never count past an end.
        private boolean confirmed(){return confirmed(3);}
        private boolean confirmed(int required){
            if(reply[0]!=null)return count>=2;
            if(count<required)return false;
            int heard=0;
            // Packet two can still collect two confirmations with a hole
            // at three or four. Keep the shorter explicit-END guard intact.
            int limit=required==3&&startsAtTwo()?WINDOW+1:WINDOW;
            for(int n=1;n<=limit;n++)if(reply[n]!=null){
                if(++heard==required)return true;
                if(reply[n].last)return false;
            }
            return false;
        }
        private boolean startsAtTwo(){
            return reply[0]==null&&reply[1]==null&&reply[2]!=null&&!reply[2].last;
        }
        private long switchAt(){
            return reply[0]!=null?last+200:Math.max(last+200,candidateAt+REORDER_MS);
        }
        private void discard(){
            if(candidate==null)return;
            java.util.Arrays.fill(reply,null);candidate=null;count=0;afterFinal=zeroAfterEnd=needsEnd=false;
        }
        @Override void end(long now){discard();super.end(now);}
        @Override long waitMillis(long now){
            long wait=super.waitMillis(now);
            return !needsEnd&&confirmed()?Math.min(wait,Math.max(1,switchAt()-now)):wait;
        }
        @Override void expire(long now){
            if(needsEnd&&now-candidateAt>=REORDER_MS)discard();
            // The old call's one-second inactivity deadline may fall
            // between the first packets of a fresh reply. Close the caller
            // on time without throwing away that pending opening.
            if(current!=null&&now-last>=1000&&reply[0]==null&&now-candidateAt<255&&
                    (startsAtTwo()||reply[1]!=null&&!reply[1].last))super.end(now);
            else super.expire(now);
            if(candidate==null)return;
            if(afterFinal&&now-candidateAt>=REORDER_MS){discard();return;}
            // Allow packet two to collect two more 40 ms frames. A single
            // later tail still expires on the original reorder deadline.
            if(reply[0]==null&&reply[1]==null&&!confirmed()&&
                    now-candidateAt>=REORDER_MS+(startsAtTwo()?80:0)){discard();return;}
            if(!needsEnd&&confirmed()){
                if(now>=switchAt())handoff(now);
            }else if(now-candidateAt>=255)discard();
        }
        private void handoff(long now){
            if(!freshReply(reply,arrived,now)){end(now);return;}
            M17.Frame[] frames=reply.clone();
            long start=candidateAt;
            end(now);
            // An explicit end from the prior station may arrive before
            // the normal 55 ms allowance for an overtaken packet zero.
            if(frames[0]==null&&now-start<REORDER_MS){
                int first=1;
                while(first<WINDOW&&frames[first]==null)first++;
                holdOpening(frames[first],start,0,WINDOW,arrived[first]);
                frames[first]=null;
                sink.activity();
            }
            for(M17.Frame f:frames)if(f!=null){
                // Time waiting for the previous caller counts toward each
                // packet's own gap deadline. Drain only after merging the batch.
                acceptOrdered(f,now,arrived[f.sequence]);
                if(f.last)break;
            }
            super.expire(now);
        }
        private void consider(M17.Frame f,long now){
            if(f.sequence>=reply.length||f.sequence==0&&f.last)return;
            if(candidate!=null&&reply[0]==null&&(f.sequence==0||f.sequence==1&&reply[1]==null)
                    &&(!same(candidate,f)||candidate.high!=f.high))discard();
            if(candidate==null){
                if(f.sequence>WINDOW)return;
                candidate=f;candidateAt=now;
            }
            if(!same(candidate,f)||candidate.high!=f.high||reply[f.sequence]!=null)return;
            reply[f.sequence]=f;arrived[f.sequence]=now;count++;
            if(f.sequence==0&&ending())zeroAfterEnd=true;
            if(!needsEnd&&confirmed()&&now>=switchAt())handoff(now);
        }
        boolean accept(M17.Frame frame,long now){
            frame.receivedAt=now;
            frame.playbackGuard=sink.radioPlaybackGuard();
            frame.confirmationTime=sink.confirmationTime(now);
            process(frame,now);
            // last advances only on admission to the ordered stream. A
            // provisional END is held for a possible earlier voice packet,
            // but cannot prove that the link is alive on its own.
            M17.Frame first=opening();
            return last==now&&(first==null||!first.last);
        }
        private void process(M17.Frame frame,long now){
            M17.Frame first=opening();
            boolean fills=same(frame,first)&&frame.high==first.high&&fillsOpening(frame,now);
            if(same(frame,current)&&frame.high==current.high){
                if(recoverFinal(frame,now))return;
                fills=fillsGap(frame,now);
            }
            // If speech wins the race with the switch timer, merge it
            // before flushing any overdue gap in the confirmed reply.
            if(!frame.last&&same(frame,candidate)&&frame.high==candidate.high&&
                    frame.sequence<reply.length&&reply[frame.sequence]==null&&
                    !needsEnd&&confirmed()&&now>=switchAt()){
                consider(frame,now);return;
            }
            if(!fills)expire(now);
            if(retired.contains(identity(frame),now))return;
            // The longer wait for packets three and four cannot resurrect
            // a stale second packet when a new opening arrives.
            if(startsAtTwo()&&frame.sequence<2&&now-candidateAt>=REORDER_MS&&!confirmed())discard();
            // A lost final frame must not swallow the next station's opening words.
            // Require a new stream start after a quiet gap. Keep the retired ID fenced.
            M17.Frame prior=current==null?opening():current;
            if(prior==null&&afterFinal){
                if(same(candidate,frame)&&candidate.high==frame.high&&frame.sequence<=WINDOW){
                    if(reply[frame.sequence]!=null)return;
                    // Replay through the ordinary opening queue, preserving
                    // its original deadline and terminal-first handling.
                    M17.Frame[] saved=reply.clone();
                    long start=candidateAt;
                    discard();
                    for(M17.Frame held:saved)if(held!=null)process(held,start);
                    process(frame,now);
                    return;
                }
                discard();
            }
            if(prior==null&&candidate!=null){
                // The previous caller may have expired between packets two and five.
                if(same(frame,candidate)&&frame.high==candidate.high&&
                        frame.sequence<=(startsAtTwo()?WINDOW+1:WINDOW)){
                    consider(frame,now);return;
                }
                discard();
            }
            if(prior!=null&&!same(frame,prior)){
                // A queued terminal still has missing speech ahead of it.
                // Preserve its original deadline while collecting the reply.
                if(current!=null&&ending()){
                    if(frame.sequence==0&&!frame.last&&candidate!=null&&!confirmed()&&
                            (!same(frame,candidate)||frame.high!=candidate.high))discard();
                    consider(frame,now);
                    return;
                }
                if(!ending()&&frame.sequence==0&&reply[0]==null&&same(frame,candidate)&&candidate.high==frame.high){
                    consider(frame,now);return;
                }
                if(frame.sequence==0&&!frame.last&&(now-last>=200||ending()))finish(now);
                else if(!ending()){
                    consider(frame,now);return;
                }
            }
            if(current!=null){
                if(!same(frame,current)||frame.high!=current.high)return;
                int behind=(current.sequence-frame.sequence)&32767;
                if(behind>=1&&behind<=WINDOW){
                    if(!frame.last)sink.lateVoice(frame);
                    return;
                }
            }else{
                M17.Frame held=opening();
                // A lone terminal is provisional until earlier voice confirms it.
                // Do not let an orphan tail suppress a later nonterminal packet.
                if(held!=null&&held.last&&!frame.last&&same(frame,held)&&
                        frame.high==held.high&&frame.sequence>held.sequence&&frame.sequence-held.sequence<=16383)end(now);
                else if(held!=null&&(!same(frame,held)||frame.high!=held.high)){
                    if(!held.last||frame.last)return;
                    end(now);
                }
                if(opening()==null){
                    if(frame.sequence>=1&&frame.sequence<=WINDOW){
                        holdOpening(frame,now,0,WINDOW);
                        if(!frame.last)sink.activity();
                        return;
                    }
                    if(frame.last)return;
                }
            }
            int queued=pendingCount();
            M17.Frame previous=current;
            acceptOrdered(frame,now);
            if(fills)expire(now);
            // The next caller may overtake both the final syllable and
            // END. After fresh current speech, silence cannot promote that
            // reply. Require END within the original reorder window.
            if(candidate!=null&&!afterFinal){
                if(ending())needsEnd=false;
                else if(queued!=pendingCount()||current!=previous){
                    if(now-candidateAt>=REORDER_MS)discard();
                    else needsEnd=true;
                }
            }
        }
    }
    final M17 radio;
    final Sink sink;
    private final java.util.function.LongSupplier clock;
    M17Receiver(M17 radio,Sink sink){this(radio,sink,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));}
    M17Receiver(M17 radio,Sink sink,java.util.function.LongSupplier clock){
        this.radio=radio;this.sink=sink;this.clock=clock;
    }
    private long now(){return clock.getAsLong();}
    void run(ReflectorPeer socket)throws IOException{
        Stream stream=new Stream(sink);
        byte[] b=new byte[55]; // one extra byte distinguishes truncation from a valid stream frame
        long started=now(),seen=started,attempt=started;
        boolean linked=false;
        ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
        try{
            while(sink.running()){
                long time=now();
                int n;
                if(linked&&time-seen>=30000){
                    n=expiry.next(socket,b,seen,"M17 connection timed out");
                    if(n==0)continue;
                }else if(linked)n=stream.queuedRepair(socket,b,time);
                else n=time>=attempt&&attempt!=started?socket.pendingReply(b):-1;
                if(n<=0){
                    if(!linked){
                        if(time-started>=9000)throw new IOException("M17 reflector did not respond");
                        if(time>=attempt){socket.send(radio.connect());attempt=time+3000;}
                    }
                    stream.expire(time);
                    long deadline=linked?seen+30000:Math.min(attempt,started+9000);
                    long wait=deadline-time;
                    wait=Math.min(wait,stream.waitMillis(time));
                    n=socket.readUntil(b,time+wait,clock);
                }
                if(!sink.running())break;
                if(n<=0)continue;
                time=now();
                if(M17.is(b,n,"NACK",4))throw new IOException("M17 reflector declined connection");
                if(M17.is(b,n,"DISC",10)||M17.is(b,n,"DISC",4)){
                    linked=false;throw new IOException("M17 reflector closed connection");
                }
                if(!linked){
                    if(time-started>=9000)throw new IOException("M17 reflector did not respond");
                    if(M17.is(b,n,"ACKN",4)){
                        socket.checkSetupPath();
                        time=now();
                        if(time-started>=9000)throw new IOException("M17 reflector did not respond");
                        linked=true;seen=time;sink.linked();
                    }
                    continue;
                }
                if(M17.is(b,n,"PING",10)){socket.send(radio.pong());seen=time;sink.heartbeat();continue;}
                M17.Frame frame=radio.parse(b,n);
                if(frame!=null&&(!radio.echo||sink.acceptingEcho())&&stream.accept(frame,time))seen=time;
            }
        }finally{
            sink.offline();
            stream.end(now());
            if(linked)try{socket.send(radio.disconnect());}catch(IOException ignored){}
        }
    }
}
