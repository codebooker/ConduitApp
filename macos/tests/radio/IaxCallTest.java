package local.relay.voice;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static local.relay.voice.IaxFrame.*;

final class IaxCallTest implements IaxCall.Sink {
    java.util.function.BooleanSupplier guard;
    public java.util.function.BooleanSupplier radioPlaybackGuard(){return guard;}
    final List<IaxFrame> sent=new ArrayList<>();
    final List<short[]> audio=new ArrayList<>();
    IaxCall call;
    IaxCodec codec;
    boolean busy;
    static byte[] ascii(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    static IaxFrame parse(byte[] wire){return IaxFrame.parse(wire,wire.length);}
    IaxFrame last(){return sent.get(sent.size()-1);}
    public void send(byte[] wire){
        assert !new String(wire,StandardCharsets.ISO_8859_1).contains("fixture-only");
        sent.add(parse(wire));
    }
    public void answered(IaxCodec c){assert codec==null;codec=c;}
    int gaps;
    public void conceal(short[] pcm){gaps++;receive(pcm);}
    public void receive(short[] pcm){audio.add(pcm);}
    public void carrier(boolean b){busy=b;}
    interface Action{void run()throws IOException;}
    static void denied(Action a){
        try{a.run();throw new AssertionError();}catch(IOException expected){}
    }
    void start(boolean locked)throws IOException{
        byte[] pw=ascii("fixture-only");
        call=new IaxCall(321,"K1XYZ","test","12345","iaxrpt",pw,locked,this);
        Arrays.fill(pw,(byte)0);call.start(0);
        IaxFrame f=last();
        assert f.command(NEW)&&f.source==321&&f.destination==0&&f.out==0&&f.in==0;
        assert f.data[0]==11&&f.number(11,2)==2&&f.number(8,4)==14&&Arrays.equals(f.field(45),ascii("DEC"))&&f.number(9,4)==4;
        assert Arrays.equals(f.field(6),ascii("test"))&&Arrays.equals(f.field(1),ascii("12345"));
        assert Arrays.equals(f.field(2),ascii("0"))&&Arrays.equals(f.field(4),ascii("0K1XYZ"));
        assert f.field(54).length==0&&f.field(7)==null;
    }
    void from(int o,int i,int type,int code,long time,byte[] data)throws IOException{
        call.accept(parse(full(567,321,time,o,i,type,code,data)),time);
    }
    void setup(boolean locked,IaxCodec requested)throws Exception{
        start(locked);
        call.accept(parse(full(222,322,0,0,1,IAX,REJECT,EMPTY)),1);
        assert call.state()==IaxCall.State.DIALING;
        byte[] token=new Elements().text(54,"token").bytes();
        call.accept(parse(full(1,321,0,0,1,IAX,CALLTOKEN,token)),2);
        assert sent.size()==2&&last().command(NEW)&&last().out==0&&last().destination==0;
        assert Arrays.equals(last().field(54),ascii("token"));
        from(0,1,IAX,AUTHREQ,5,new Elements().number(14,2,2).text(15,"synthetic-nonce").bytes());
        assert last().command(AUTHREP)&&last().out==1&&last().in==1;
        assert Arrays.equals(last().field(16),ascii("886cf888551f5464f4148e7bec21e23d"));
        assert last().field(7)==null;
        from(0,1,IAX,AUTHREQ,5,EMPTY);
        assert last().command(ACK)&&last().in==1;
        from(2,2,CONTROL,ANSWER,9,EMPTY);
        assert last().command(VNAK)&&last().in==1&&!call.canKey(9);
        from(1,2,IAX,ACCEPT,10,new Elements().number(9,requested.mask,4).number(56,requested.mask,9).bytes());
        assert last().command(ACK)&&last().time==10&&last().in==2&&last().out==2;
        assert call.state()==IaxCall.State.ACCEPTED&&!call.canKey(10);
        denied(()->call.transmit(new short[160],11));
        from(2,2,CONTROL,ANSWER,12,EMPTY);
        assert codec==requested&&call.state()==IaxCall.State.ANSWERED;
    }
    // Long media-clock tests need the ordinary ten-second keepalives too.
    int keepAliveUntil(long end,int remoteSequence)throws IOException{
        int ack=2;
        for(long t=10012;t<end;t+=10000){
            call.tick(t);
            assert last().command(PING)&&!last().retry;
            ack=(last().out+1)&255;
            from(remoteSequence,ack,IAX,ACK,t+1,EMPTY);
        }
        return ack;
    }
    void exercise(boolean locked,IaxCodec requested)throws Exception{
        setup(locked,requested);
        short[] input=new short[160];for(int j=0;j<input.length;j++)input[j]=(short)(j*160-9000);
        byte[] speech=codec.law.encode(input);
        call.accept(parse(mini(567,0,speech)),13);
        from(3,2,CONTROL,KEY,14,EMPTY);
        assert busy&&!call.canKey(14);
        denied(()->call.transmit(input,15));
        int ack=keepAliveUntil(65530,4);
        from(4,ack,VOICE,codec.mask,65530,speech);
        for(int source:new int[]{999,567,567})call.accept(parse(mini(source,65550,speech)),65550);
        assert audio.size()==2&&Arrays.equals(audio.get(0),codec.law.decode(speech));
        from(5,ack,CONTROL,UNKEY,65571,EMPTY);
        assert !busy;
        if(locked){
            denied(()->call.transmit(input,65572));
            assert sent.stream().noneMatch(f->f.type==VOICE||f.type==CONTROL);
        }else{
            call.transmit(input,65572);call.transmit(input,65592);
            assert last().mini&&Arrays.equals(last().data,speech);
            IaxFrame start=sent.get(sent.size()-3),voice=sent.get(sent.size()-2);
            assert start.type==CONTROL&&start.code==KEY&&voice.type==VOICE&&!voice.mini;
            assert voice.out==ack+1&&voice.in==6&&voice.code==codec.mask;
            from(6,ack+2,IAX,QUELCH,65600,EMPTY);
            assert last().type==CONTROL&&last().code==UNKEY;
            denied(()->call.transmit(input,65602));
            from(7,ack+3,IAX,UNQUELCH,65603,EMPTY);
            // Two frames in one callback, then a quick re-key before
            // the local clock catches up with the mini-frame timestamp.
            call.transmit(input,65604);call.transmit(input,65604);
            call.release(65605);
            assert last().code==UNKEY&&last().time==65625;
            call.transmit(input,65606);
            assert last().type==VOICE&&!last().mini&&last().time==65626;
            call.release(65607);
            assert last().code==UNKEY&&last().time==65627;
        }
        call.disconnect(65620);
        if(!locked)assert last().time==65628;
        assert last().command(HANGUP)&&call.state()==IaxCall.State.CLOSED;
        denied(()->call.transmit(input,65630));
    }
    void timers()throws Exception{
        start(true);
        for(long now:new long[]{500,1500,3500,7500}){
            call.tick(now);assert last().retry&&last().command(NEW)&&last().out==0;
        }
        denied(()->call.tick(11500));
        assert call.state()==IaxCall.State.CLOSED;
    }
    void requestedRetry()throws Exception{
        setup(true,IaxCodec.ULAW);
        // Queue 255, 0 and 1. A request for 0 acknowledges only 255.
        for(int j=0;j<254;j++)from(3+j,2+j,IAX,PING,100+j,EMPTY);
        from(1,255,IAX,PING,354,EMPTY);
        from(2,255,IAX,LAGRQ,355,EMPTY);
        int count=sent.size();
        for(int i=0;i<12;i++)from(3,0,IAX,VNAK,360+i,EMPTY);
        assert sent.size()==count+2;
        assert sent.get(count).retry&&sent.get(count).command(PONG)&&sent.get(count).out==0;
        assert last().retry&&last().command(LAGRP)&&last().out==1;
        from(3,255,IAX,VNAK,610,EMPTY);
        from(3,4,IAX,VNAK,620,EMPTY);
        assert sent.size()==count+2;
        call.tick(854);
        assert sent.size()==count+3&&last().out==0;
        call.tick(855);
        assert sent.size()==count+4&&last().out==1;
        from(3,1,IAX,VNAK,1060,EMPTY);
        assert sent.size()==count+5&&last().out==1;
        from(3,2,IAX,ACK,1061,EMPTY);
        call.tick(9000);
        assert sent.size()==count+5&&call.state()==IaxCall.State.ANSWERED;
        call.close();
    }
    void lossDeadline()throws Exception{
        setup(true,IaxCodec.ULAW);
        from(3,2,IAX,PING,100,EMPTY);
        int original=sent.size();
        for(long now=110;now<11600;now+=10){
            from(4,2,IAX,VNAK,now,EMPTY);
            call.tick(now);
        }
        denied(()->call.tick(11600));
        // Four scheduled retries and one requested resend per interval.
        long repeats=sent.subList(original,sent.size()).stream()
            .filter(f->f.command(PONG)&&f.out==2&&f.retry).count();
        assert repeats==9:repeats;
        assert call.state()==IaxCall.State.CLOSED;
        System.out.println("PASS duplicate IAX retransmission requests, stale and future sequence numbers, wrap and fixed timeout");
    }
    void idleChecks()throws Exception{
        setup(false,IaxCodec.ULAW);
        int seq=3,ack=2;
        for(int i=1;i<=10;i++){
            long now=i*9000L;
            from(seq++,ack,IAX,PING,now,EMPTY);
            assert last().command(PONG);
            from(seq,++ack,IAX,ACK,now+5,EMPTY);
            if(call.nextEvent()<now+9000){
                long due=call.nextEvent();
                call.tick(due);assert last().command(PING);
                from(seq,++ack,IAX,ACK,due+5,EMPTY);
            }
            assert call.canKey(now+8999);
        }
        long probes=sent.stream().filter(f->f.command(PING)).count();
        System.out.println("IAX idle local probes during ten confirmed peer checks: "+probes);
        assert probes==0;
        // A repeated ACK cannot keep a vanished route alive.
        from(seq,ack,IAX,ACK,99999,EMPTY);
        assert call.nextEvent()==100000;
        call.tick(100000);assert last().command(PING);
        call.close();
    }
    void latePongAck()throws Exception{
        setup(false,IaxCodec.ULAW);
        from(3,2,IAX,PING,9000,EMPTY);
        call.tick(9500);assert last().command(PONG)&&last().retry;
        from(4,3,IAX,ACK,9505,EMPTY);
        assert call.nextEvent()==10012;
        call.tick(10012);assert last().command(PING);
        call.close();
    }
    void missingAck()throws Exception{
        setup(false,IaxCodec.ULAW);
        from(3,2,IAX,PING,9800,EMPTY);
        from(4,2,IAX,ACK,9900,EMPTY);
        assert call.nextEvent()==10012;
        call.tick(10012);assert last().command(PING);
        call.tick(10300);assert last().command(PONG)&&last().retry;
        call.close();
    }
    void wrap()throws Exception{
        setup(true,IaxCodec.ULAW);
        for(int j=0;j<520;j++){
            from(3+j,2+j,IAX,PING,100+j,EMPTY);
            assert last().command(PONG)&&last().time==100+j&&last().out==((2+j)&255);
        }
        from(523,522,IAX,LAGRQ,700,EMPTY);
        assert last().command(LAGRP)&&last().time==700;
        from(524,523,IAX,ACK,701,EMPTY);
        int count=sent.size();call.tick(5000);assert sent.size()==count;
        // Last confirmed PONG was sent at 619. LAGRP cannot move the check.
        assert call.nextEvent()==10619;
        call.tick(10619);assert last().command(PING);
        denied(()->from(524,524,IAX,HANGUP,10620,EMPTY));
        assert call.state()==IaxCall.State.CLOSED;
    }
    void asterisk()throws Exception{
        setup(true,IaxCodec.ULAW);
        byte[] clear=full(567,321,15,3,2,CONTROL,0,EMPTY);
        clear[11]=(byte)255;
        IaxFrame stop=parse(clear);
        assert stop!=null&&stop.type==CONTROL&&stop.code==-1;
        call.accept(stop,15);
        assert last().command(ACK)&&last().in==4;
        call.accept(stop,16);
        assert last().command(ACK)&&last().in==4;
        clear[10]=VOICE;
        assert parse(clear)==null;
        byte[] tone=new byte[160];Arrays.fill(tone,(byte)155);
        from(4,2,VOICE,4,20,tone);
        assert last().command(ACK)&&last().in==5&&audio.size()==1&&audio.get(0).length==160;
        int before=sent.size();
        for(int i=0;i<1000;i++)from(6,2,VOICE,4,40,tone);
        assert sent.size()==before+1&&last().command(VNAK)&&last().in==5&&last().out==5;
        from(6,2,VOICE,4,140,tone);
        assert sent.size()==before+2;
        from(5,2,VOICE,4,141,tone);
        from(7,2,VOICE,4,142,tone);
        assert last().command(VNAK)&&last().in==6&&sent.size()==before+4;
        call.close();
        System.out.println("PASS Asterisk CONTROL -1, first voice, duplicate control and bounded repeat requests per gap");
    }
    static void terminal(int type,int code,byte[] fields,String expected)throws Exception{
        for(boolean accepted:new boolean[]{false,true}){
            IaxCallTest t=new IaxCallTest();
            t.start(false);
            if(accepted)t.from(0,1,IAX,ACCEPT,1,new Elements().number(9,4,4).bytes());
            int seq=accepted?1:0;
            try{
                t.from(seq,1,type,code,2,fields);
                throw new AssertionError("ignored "+expected);
            }catch(IOException e){
                assert expected.equals(e.getMessage()):e.getMessage();
                assert !RouteChange.retryable(e.getMessage());
            }
            assert t.last().command(ACK)&&t.last().in==seq+1;
            assert t.call.state()==IaxCall.State.CLOSED&&!t.call.canKey(3)&&t.codec==null;
        }
    }
    static void lateAccess(boolean web)throws Exception{
        String reason=web?"AllStarLink declined login • check account":"AllStarLink registration refused";
        for(int phase=0;phase<3;phase++){
            IaxCallTest old=new IaxCallTest(),next=new IaxCallTest();
            old.start(false);
            next.call=new IaxCall(321,"K1XYZ",web?"allstar-public":"radio",web?"s":"12345",
                web?"allstar-public":"radio",web?ascii("allstar"):EMPTY,false,next);
            if(web){
                byte[] token=new byte[64];Arrays.fill(token,(byte)'a');
                next.call.appAuth("12345",token);
            }else next.call.registered("54321");
            next.call.inheritEnd(old.call);
            next.call.start(0);
            if(phase>0){
                next.from(0,1,IAX,ACCEPT,10,new Elements().number(9,4,4).bytes());
                next.from(1,1,CONTROL,ANSWER,12,EMPTY);
                if(phase==2){
                    next.call.tick(1620);
                    assert next.call.canKey(1621);
                    next.call.transmit(new short[160],1622);
                }
            }
            int before=next.sent.size();
            old.call.accessDenied(reason);
            assert !next.call.canKey(1623);
            try{next.call.tick(1624);throw new AssertionError("renewal ignored");}
            catch(IOException e){assert reason.equals(e.getMessage());}
            if(web&&phase==1)assert next.codec==null:"announced a refused Web Transceiver call";
            assert next.sent.size()==before+phase&&next.call.state()==IaxCall.State.CLOSED;
            if(phase>0)assert next.last().command(HANGUP);
            old.call.close();
        }
    }
    static void lateDisposition()throws Exception{
        int cases=0;
        for(String reason:new String[]{"AllStarLink declined login • check account",
                "AllStarLink registration refused","AllStarLink registration declined • check node password",
                "IAX call ended"}){
            for(int phase=0;phase<7;phase++){
                IaxCallTest old=new IaxCallTest(),next=new IaxCallTest();
                old.start(false);
                next.call=new IaxCall(321,"K1XYZ","test","12345","iaxrpt",ascii("fixture-only"),false,next);
                next.call.inheritEnd(old.call);
                next.call.start(0);
                old.call.accessDenied("AllStarLink network unavailable");
                assert next.call.endReason()==null;
                if(phase==3)next.from(0,1,IAX,AUTHREQ,5,new Elements().number(14,2,2).text(15,"nonce").bytes());
                if(phase>=4)next.from(0,1,IAX,ACCEPT,10,new Elements().number(9,4,4).bytes());
                if(phase>=5){
                    next.from(1,1,CONTROL,ANSWER,12,EMPTY);
                    assert next.call.canKey(13);
                    if(phase==6)next.call.transmit(new short[160],14);
                }
                int before=next.sent.size();
                if(reason.startsWith("IAX"))denied(()->old.from(0,1,IAX,HANGUP,19,EMPTY));
                else old.call.accessDenied(reason);
                assert reason.equals(next.call.endReason());
                assert !next.call.canKey(20);
                try{
                    switch(phase){
                        case 1:next.from(0,1,IAX,AUTHREQ,21,new Elements().number(14,2,2).text(15,"nonce").bytes());break;
                        case 2:next.from(0,1,IAX,CALLTOKEN,21,new Elements().text(54,"token").bytes());break;
                        case 4:next.from(1,1,CONTROL,ANSWER,21,EMPTY);break;
                        default:next.call.tick(1000);
                    }
                    throw new AssertionError("late refusal ignored at phase "+phase);
                }catch(IOException expected){assert reason.equals(expected.getMessage()):expected;}
                assert next.call.state()==IaxCall.State.CLOSED;
                next.call.disconnect(1100);
                assert next.sent.size()==before+(phase==6?2:phase>=3?1:0);
                if(phase>=3)assert next.last().command(HANGUP);
                if(phase==6)assert next.sent.get(before).type==CONTROL&&next.sent.get(before).code==UNKEY;
                old.call.close();
                cases++;
            }
        }
        System.out.println("PASS "+cases+" delayed AllStarLink and IAX refusals after recovery started");
    }
    static void saturatedRelease()throws Exception{
        for(int phase=0;phase<4;phase++){
            IaxCallTest t=new IaxCallTest();
            t.setup(false,IaxCodec.ULAW);
            if(phase!=3)t.call.transmit(new short[160],20);
            int pings=phase==3?32:30;
            for(int i=0;i<pings;i++)t.from(3+i,2,IAX,PING,30+i,EMPTY);
            int before=t.sent.size();
            if(phase==0)t.call.disconnect(90);
            else if(phase==1)denied(()->t.call.release(90));
            else denied(()->t.from(3+pings,2,IAX,PING,90,EMPTY));
            t.call.disconnect(91);
            assert t.call.state()==IaxCall.State.CLOSED&&!t.call.canKey(91);
            assert t.sent.size()==before+(phase==2?3:2):"missing release at "+phase;
            IaxFrame hangup=t.last();
            assert hangup.command(HANGUP)&&hangup.destination==567;
            if(phase!=3){
                IaxFrame release=t.sent.get(t.sent.size()-2);
                assert release.type==CONTROL&&release.code==UNKEY&&release.out==34;
                assert hangup.out==35&&hangup.time>release.time;
            }else assert hangup.out==34;
        }
        System.out.println("PASS IAX retry queue saturation on disconnect, release, keyed and idle replies");
    }
    public static void main(String[] args)throws Exception{
        saturatedRelease();
        lateAccess(true);lateAccess(false);
        lateDisposition();
        terminal(CONTROL,5,EMPTY,"IAX node busy");
        terminal(CONTROL,8,EMPTY,"IAX congestion • try later");
        terminal(CONTROL,1,EMPTY,"IAX call ended");
        for(int cmd:new int[]{HANGUP,REJECT}){
            String fallback=cmd==REJECT?"IAX node declined the call":"IAX call ended";
            terminal(IAX,cmd,new Elements().text(22,"private").number(42,17,1).bytes(),"IAX node busy");
            terminal(IAX,cmd,new Elements().number(42,34,1).bytes(),"IAX no channel available");
            terminal(IAX,cmd,new Elements().number(42,19,1).bytes(),"IAX destination did not answer");
            terminal(IAX,cmd,new Elements().number(42,17,1).number(42,17,1).bytes(),fallback);
            terminal(IAX,cmd,new byte[]{42,2,17},fallback);
        }
        System.out.println("PASS IAX immediate or post-ACCEPT busy, congestion and sanitized cause codes, no retry");
        new IaxCallTest().asterisk();
        for(IaxCodec codec:new IaxCodec[]{IaxCodec.ULAW,IaxCodec.ALAW})for(boolean locked:new boolean[]{true,false})new IaxCallTest().exercise(locked,codec);
        new IaxCallTest().idleChecks();new IaxCallTest().missingAck();new IaxCallTest().latePongAck();
        new IaxCallTest().requestedRetry();new IaxCallTest().lossDeadline();
        new IaxCallTest().timers();new IaxCallTest().wrap();
        var plain=new IaxCallTest();plain.start(false);
        denied(()->plain.from(0,1,IAX,AUTHREQ,1,new Elements().number(14,1,2).bytes()));
        assert plain.call.state()==IaxCall.State.CLOSED;
        plain.call.disconnect(2);
        assert plain.sent.size()==3&&plain.sent.get(1).command(ACK)&&plain.last().command(HANGUP)
            &&plain.last().destination==567&&plain.last().out==1&&plain.last().in==1:"challenge left call allocated";
        var keyed=new IaxCallTest();
        keyed.setup(false,IaxCodec.ULAW);
        keyed.call.transmit(new short[160],20);
        int before=keyed.sent.size();
        denied(()->keyed.from(3,2,IAX,AUTHREQ,30,EMPTY));
        keyed.call.disconnect(31);
        assert keyed.sent.size()==before+3&&keyed.sent.get(before).command(ACK);
        IaxFrame release=keyed.sent.get(before+1);
        assert release.type==CONTROL&&release.code==UNKEY&&keyed.last().command(HANGUP);
        var bad=new IaxCallTest();bad.start(false);
        denied(()->bad.from(0,1,IAX,ACCEPT,1,new Elements().number(9,16,4).bytes()));
        assert !bad.call.canKey(1)&&bad.call.state()==IaxCall.State.CLOSED&&bad.last().command(HANGUP);
        assert parse(new byte[100])==null&&parse(new byte[]{-128,1,0,1})==null;
        byte[] frame=new byte[]{(byte)0x81,0x23,2,1,-1,-1,-1,-1,-2,-1,2,(byte)0x82,1,2};
        IaxFrame f=parse(frame);
        assert f.source==291&&f.destination==513&&f.code==4&&f.time==4294967295L&&f.in==255;
        denied(()->f.field(1));
        var dup=parse(full(1,2,0,0,0,IAX,ACCEPT,new Elements().number(9,4,4).number(9,8,4).bytes()));
        denied(dup::negotiated);
        System.out.println("PASS IAX2 token, challenge, G.711 negotiation, answer, call isolation, loss, retry bounds, busy, key, release and sequence wraps");
    }
}
