package local.relay.voice;

import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import static local.relay.voice.IaxFrame.*;

/** Synthetic IAX packets through the Mac playback queue. No network or microphone. */
final class MacIaxTimingTest {
    static Master radio(Session s){
        if(s.mode==QuickTune.Mode.IAX)return MacCallerLevelTest.radio(s);
        IaxNode route=s.mode==QuickTune.Mode.NODE?
            new IaxNode(Destination.nodeCode("12345"),new NodeLease.Registry(){
                public String number(){return "54321";}
                public java.net.InetSocketAddress resolve(String n,BooleanSupplier active){throw new AssertionError();}
                public int register(String call,BooleanSupplier active){throw new AssertionError();}
            }):new IaxNode(Destination.aslCode("12345"),(station,node,active)->{throw new AssertionError();});
        return new Master("N0ABC",route,null,s);
    }
    static void verify(Conduit app)throws Exception{
        blockedSession(app);
        for(var mode:new QuickTune.Mode[]{QuickTune.Mode.IAX,QuickTune.Mode.NODE,QuickTune.Mode.ASL}){
            iax(app,mode);
            iaxBlocks(app,mode);
        }
    }
    private static void blockedSession(Conduit app)throws Exception{
        var s=app.session=new Session(app,true,QuickTune.Mode.IAX,()->0);
        var m=s.link=radio(s);
        try{
            // The first half is still fresh when the second half arrives.
            // The assembled block then waits for the Session monitor.
            var worker=new java.util.concurrent.FutureTask<Void>(()->{
                m.iax.audio(new short[80]);
                m.iax.conceal(new short[80]);
                return null;
            });
            Thread thread=new Thread(worker);
            synchronized(s){
                thread.start();
                long deadline=Master.now()+2000;
                while(thread.getState()!=Thread.State.BLOCKED&&Master.now()<deadline)Thread.sleep(1);
                assert thread.getState()==Thread.State.BLOCKED;
                Thread.sleep(1250);
            }
            worker.get(2,TimeUnit.SECONDS);
            assert s.drops==1&&s.clip.size()==0&&s.queue.isEmpty()&&s.sampleCount==0;
            long now=Master.now();
            m.iax.audioAt(new short[80],false,now-40);
            m.iax.audioAt(new short[80],true,now);
            var block=s.queue.remove();
            assert s.waitNanos(block,TimeUnit.MILLISECONDS.toNanos(now))==20_000_000L;
            assert s.clip.size()==320&&s.signal.filledMs()==10;
            m.iax.audioAt(null,false,now-5000);
            assert s.sampleCount==0;
            System.out.println("PASS Mac IAX blocked 1250 ms, no expired replay, fresh mixed audio and end");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void iax(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,true,mode,()->0);
        var m=s.link=radio(s);
        boolean wt=mode==QuickTune.Mode.ASL,node=mode==QuickTune.Mode.NODE;
        long base=Master.now()-(wt?1900:300);
        long[] clock={base};
        long voiceAt=base+(wt?1500:0);
        var peer=new IaxPeer(99,"N0ABC",wt?"allstar-public":node?"radio":"fixture","12345",
                "iaxrpt",new byte[]{1},true,m.iax,()->clock[0]);
        if(wt)peer.appAuth("12345",IaxCallTest.ascii("a".repeat(64)));
        if(node)peer.registered("54321");
        var wire=new ReflectorPeer(){
            int step;
            public void send(byte[] data){}
            public int readFor(byte[] dst,long wait){
                byte[] packet;
                switch(step++){
                    case 0->{clock[0]=base+10;packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());}
                    case 1->{clock[0]=base+20;packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);}
                    case 2->{clock[0]=voiceAt+40;packet=full(47,99,40,2,1,VOICE,4,new byte[160]);}
                    case 3->{clock[0]=voiceAt+60;packet=mini(47,80,new byte[160]);}
                    case 4->{clock[0]=voiceAt+75;packet=mini(47,60,new byte[160]);}
                    case 5->{
                        if(wt){
                            assert s.queue.isEmpty()&&s.clip.size()==0:"early WT audio";
                            clock[0]=base+1620;return 0;
                        }
                        m.cancelled=true;return 0;
                    }
                    default->{m.cancelled=true;return 0;}
                }
                System.arraycopy(packet,0,dst,0,packet.length);return packet.length;
            }
        };
        try{
            peer.run(wire);
            assert s.queue.size()==3:mode+" blocks "+s.queue.size();
            for(int offset:new int[]{40,75,60}){
                var block=s.queue.remove();
                long at=base+(wt?1620:offset);
                assert block.arrival().millis()==at:mode+" time "+(block.arrival().millis()-base)+" expected "+(at-base);
                assert block.queuedAt()==TimeUnit.MILLISECONDS.toNanos(at);
                assert s.waitNanos(block,TimeUnit.MILLISECONDS.toNanos(at+40))==20_000_000L;
            }
            assert s.clip.size()==960;
            System.out.println("PASS "+mode+" out-of-order IAX voice timing and admission");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void iaxBlocks(Conduit app,QuickTune.Mode mode)throws Exception{
        var s=app.session=new Session(app,true,mode,()->0);
        var m=s.link=radio(s);
        try{
            long at=Master.now()-400;
            var rx=m.iax;
            rx.audioAt(new short[80],false,at);
            assert s.queue.isEmpty();
            assert m.bufferedOpeningMillis()>0&&m.channelBusy(0)&&m.occupied();
            rx.audioAt(new short[240],false,at+10);
            assert m.bufferedOpeningMillis()==0;
            assert s.queue.remove().arrival().millis()==at;
            assert s.queue.remove().arrival().millis()==at+10;
            rx.audioAt(new short[160],true,at+50);
            assert s.queue.remove().arrival().millis()==at+50;
            assert s.signal.filledMs()==20;
            rx.audioAt(new short[80],true,at+70);
            rx.audioAt(new short[80],false,at+60);
            assert s.queue.remove().arrival().millis()==at+60;
            assert s.signal.filledMs()==30;
            rx.audioAt(new short[80],false,at+90);
            rx.audio(null);
            assert s.queue.remove().arrival().millis()==at+90;
            assert s.queue.isEmpty()&&s.sampleCount==0;
            rx.audioAt(new short[160],false,Master.now()-1200);
            assert s.queue.isEmpty();
            int drops=s.drops;
            s.iaxAudio(new byte[320],null,160,false,Master.now()-1200);
            assert s.drops==drops+1&&s.queue.isEmpty()&&s.sampleCount==0;
            rx.audioAt(new short[80],false,Master.now()-1200);
            rx.audioAt(new short[160],false,at+120);
            assert s.queue.size()==1;
            var last=s.queue.remove();
            assert last.arrival().millis()==at+120;
            assert last.arrival().current(at+130,1189);
            assert !last.arrival().current(at+130,1190);
            System.out.println("PASS Mac "+mode+" mixed blocks, repair accounting, speaker expiry across sleep");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
}
