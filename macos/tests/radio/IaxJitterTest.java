package local.relay.voice;

import java.util.*;
import static local.relay.voice.IaxFrame.*;
import static local.relay.voice.IaxCallTest.parse;

final class IaxJitterTest {
    static byte[] packet(int n){
        byte[] b=new byte[160];
        Arrays.fill(b,(byte)(128+n));
        return b;
    }
    static IaxCallTest begin(long time)throws Exception{
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.ULAW);
        t.call.accept(parse(full(567,321,time,3,2,VOICE,4,packet(0))),15);
        assert t.audio.size()==1;
        return t;
    }
    static void miniAt(IaxCallTest t,long time,int n,long arrival)throws Exception{
        t.call.accept(parse(mini(567,time,packet(n))),arrival);
    }
    static void order(long start)throws Exception{
        IaxCallTest t=begin(start);
        try(IaxCall c=t.call){
            miniAt(t,start+60,3,20);
            miniAt(t,start+40,2,22);
            miniAt(t,start+40,9,23);
            assert t.audio.size()==1&&c.nextEvent()==65;
            miniAt(t,start+20,1,25);
            miniAt(t,start+20,9,26);
            assert t.audio.size()==4&&c.nextEvent()>=126;
            for(int i=0;i<4;i++)assert Arrays.equals(t.audio.get(i),G711.ULAW.decode(packet(i)));
            c.accept(parse(full(567,321,start+100,4,2,VOICE,4,packet(5))),28);
            miniAt(t,start+80,4,29);
            assert t.audio.size()==6;
            for(int i=4;i<6;i++)assert Arrays.equals(t.audio.get(i),G711.ULAW.decode(packet(i)));
        }
    }
    static void readyAtTick(long start)throws Exception{
        for(int now:new int[]{64,65,73,140})for(boolean change:new boolean[]{false,true}){
            IaxCallTest t=begin(start);
            try(IaxCall c=t.call){
                miniAt(t,start+60,3,20);
                assert c.nextEvent()==65;
                // The reader can find a duplicate and a newer mini ahead of the repair.
                miniAt(t,start+60,3,now);
                miniAt(t,start+80,4,now);
                miniAt(t,start+40,2,now);
                assert c.nextEvent()==65&&t.audio.size()==1:"early concealment at "+now;
                if(change)c.accept(parse(full(567,321,start+20,4,2,VOICE,8,packet(1))),now);
                else miniAt(t,start+20,1,now);
                c.tick(now);
                assert t.audio.size()==5&&t.gaps==0;
                for(int i=1;i<=4;i++)assert Arrays.equals(t.audio.get(i),
                    (change?G711.ALAW:G711.ULAW).decode(packet(i)));
            }
        }
        IaxCallTest late=begin(start);
        try(IaxCall c=late.call){
            miniAt(late,start+40,2,20);
            miniAt(late,start+20,1,141);
            c.tick(141);
            assert late.gaps==1&&late.audio.size()==3;
            assert Arrays.equals(late.audio.get(2),G711.ULAW.decode(packet(2)));
        }
    }
    static void lawSwitch(long start)throws Exception{
        for(boolean headerFirst:new boolean[]{false,true}){
            IaxCallTest t=begin(start);
            try(IaxCall c=t.call){
                // The full frame marks the first A-law block. Minis on either
                // side have no format field and must inherit in media order.
                byte[] header=full(567,321,start+40,4,2,VOICE,8,packet(2));
                if(headerFirst)c.accept(parse(header),30);
                else miniAt(t,start+60,3,30);
                assert t.audio.size()==1:"premature output";
                miniAt(t,start+20,1,32);
                if(headerFirst)miniAt(t,start+60,3,34);
                else c.accept(parse(header),34);
                miniAt(t,start+80,4,36);
                assert t.audio.size()==5:t.audio.size();
                for(int k=0;k<5;k++)assert Arrays.equals(t.audio.get(k),
                    (k<2?G711.ULAW:G711.ALAW).decode(packet(k))):"wrong law at "+k;
            }
        }
    }
    static void lateFormat()throws Exception{
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            miniAt(t,140,2,20);
            c.tick(65);
            assert t.audio.size()==3;
            c.accept(parse(full(567,321,120,4,2,VOICE,8,packet(1))),70);
            assert t.audio.size()==3;
            miniAt(t,160,3,75);
            assert Arrays.equals(t.audio.get(3),G711.ALAW.decode(packet(3)));
            c.accept(parse(full(567,321,100,5,2,VOICE,4,packet(0))),80);
            miniAt(t,180,4,85);
            assert t.audio.size()==5&&Arrays.equals(t.audio.get(4),G711.ALAW.decode(packet(4)));
        }
    }
    static void voicedLoss()throws Exception{
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.ULAW);
        try(IaxCall c=t.call){
            short[] tone=new short[160];
            for(int i=0;i<160;i++)tone[i]=(short)(5000*Math.sin(i*Math.PI/20));
            c.accept(parse(full(567,321,100,3,2,VOICE,4,G711.ULAW.encode(tone))),15);
            miniAt(t,160,1,30);
            c.tick(75);
            assert t.audio.size()==3;
            assert t.gaps==1;
            short[] gap=t.audio.get(1);
            assert gap.length==320&&Math.abs(gap[90])>3000&&Math.abs(gap[250])<2000;
            assert gap[319]>0;
        }
        System.out.println("PASS IAX timestamp loss preserves a voiced tail and fades to the next packet");
    }
    static void loss()throws Exception{
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            miniAt(t,140,2,30);
            miniAt(t,160,3,50);
            c.tick(74);assert t.audio.size()==1&&c.nextEvent()==75;
            c.tick(75);assert t.audio.size()==4;
            short[] gap=t.audio.get(1);
            assert gap.length==160&&gap[0]>0&&gap[80]==0&&gap[159]>0;
            miniAt(t,120,1,76);assert t.audio.size()==4;
            miniAt(t,3000,4,77);assert t.audio.size()==5;
            miniAt(t,3040,6,78);
            t.from(4,2,CONTROL,UNKEY,79,EMPTY);
            assert t.audio.size()==7&&c.nextEvent()>=579;
            t.from(5,2,CONTROL,KEY,80,EMPTY);
            miniAt(t,3100,7,81);assert t.audio.size()==8;
            miniAt(t,3140,9,82);
            c.close();c.tick(140);assert t.audio.size()==8;
        }
    }
    static void idle()throws Exception{
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            c.finishBurst();
            miniAt(t,140,2,500);
            assert t.audio.size()==2&&c.nextEvent()>=600;
            miniAt(t,280,4,510);
            assert t.audio.size()==2;
            c.accept(parse(mini(567,160,new byte[960])),525);
            assert t.audio.size()==4&&t.audio.get(2).length==960;
        }
    }
    static void bounds()throws Exception{
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            for(int i=0;i<6;i++)miniAt(t,140+i,i,20+i);
            assert t.audio.size()==8&&c.nextEvent()>=530;
            miniAt(t,185,8,40);
            t.from(4,2,VOICE,8,205,packet(9));
            assert Arrays.equals(t.audio.get(t.audio.size()-1),G711.ALAW.decode(packet(9)));
        }
    }
    static void resume()throws Exception{
        for(long idle:new long[]{32767,32768,36000,65536,92000,132000}){
            IaxCallTest t=begin(1520);
            try(IaxCall c=t.call){
                c.finishBurst();
                miniAt(t,1520+idle,1,15+idle);
                miniAt(t,1520+idle,2,16+idle);
                miniAt(t,1520+idle-20,0,17+idle);
                miniAt(t,1520+idle+20,3,35+idle);
                assert t.audio.size()==3&&Arrays.equals(t.audio.get(1),G711.ULAW.decode(packet(1)));
                assert Arrays.equals(t.audio.get(2),G711.ULAW.decode(packet(3)));
            }
        }
        IaxCallTest t=begin(900);
        t.call.finishBurst();
        miniAt(t,800,5,36015);
        assert t.audio.size()==1;
        t.call.close();
    }
    static void missingHeader()throws Exception{
        IaxCallTest t=new IaxCallTest();t.setup(false,IaxCodec.ULAW);
        try(IaxCall c=t.call){
            int before=t.sent.size();
            c.accept(parse(mini(321,20,packet(7))),15);
            assert t.sent.size()==before;
            miniAt(t,65560,2,16);miniAt(t,65540,1,18);miniAt(t,65540,3,20);
            assert !c.canKey(20)&&t.audio.isEmpty()&&t.sent.size()==before+1;
            assert t.last().command(VNAK)&&t.last().in==3;
            c.accept(parse(full(567,321,65520,3,2,VOICE,4,packet(0))),25);
            assert t.audio.size()==3&&t.last().command(ACK);
            for(int j=0;j<3;j++)assert Arrays.equals(t.audio.get(j),G711.ULAW.decode(packet(j)));
        }
        IaxCallTest late=new IaxCallTest();late.setup(false,IaxCodec.ULAW);
        try(IaxCall c=late.call){
            miniAt(late,120,7,15);
            assert !c.canKey(16)&&c.canKey(136);
            c.accept(parse(full(567,321,100,3,2,VOICE,4,packet(0))),150);
            assert late.audio.size()==1;
        }
        IaxCallTest interrupted=new IaxCallTest();interrupted.setup(true,IaxCodec.ULAW);
        miniAt(interrupted,120,4,20);
        interrupted.from(3,2,CONTROL,UNKEY,25,EMPTY);
        interrupted.from(4,2,CONTROL,KEY,26,EMPTY);
        interrupted.from(5,2,VOICE,4,100,packet(0));
        assert interrupted.audio.size()==1;
        interrupted.call.close();
    }
    static void opening(long start,boolean delayedKey,int duplicates)throws Exception{
        IaxCallTest t=new IaxCallTest();t.setup(false,IaxCodec.ULAW);
        try(IaxCall c=t.call){
            int seq=delayedKey?4:3;
            byte[] header=full(567,321,start,seq,2,VOICE,4,packet(0));
            if(delayedKey)c.accept(parse(header),14); // KEY lost, full frame will be retried
            miniAt(t,start+60,3,15);
            for(int k=0;k<duplicates;k++)miniAt(t,start+60,9,16);
            miniAt(t,start+20,1,19);
            miniAt(t,start+40,2,20);
            assert t.audio.isEmpty()&&!c.canKey(20);
            if(delayedKey)c.accept(parse(full(567,321,start-1,3,2,CONTROL,KEY,EMPTY)),21);
            c.accept(parse(header),22);
            c.tick(80);
            assert t.audio.size()==4:"missing opening speech "+t.audio.size();
            for(int i=0;i<4;i++)assert Arrays.equals(t.audio.get(i),G711.ULAW.decode(packet(i))):"missing block "+i;
        }
    }
    static void partialExpiry()throws Exception{
        IaxCallTest t=new IaxCallTest();t.setup(false,IaxCodec.ULAW);
        try(IaxCall c=t.call){
            miniAt(t,140,2,15);
            miniAt(t,120,1,95);
            assert !c.canKey(136):"fresh packet ignored";
            c.accept(parse(full(567,321,100,3,2,VOICE,4,packet(0))),140);
            assert t.audio.size()==2&&Arrays.equals(t.audio.get(1),G711.ULAW.decode(packet(1)));
        }
    }
    static IaxCallTest released(long start,boolean locked)throws Exception{
        IaxCallTest t=new IaxCallTest();
        t.setup(locked,IaxCodec.ULAW);
        t.call.accept(parse(full(567,321,start-200,3,2,CONTROL,KEY,EMPTY)),14);
        t.call.accept(parse(full(567,321,start-200,4,2,VOICE,4,packet(0))),15);
        t.call.accept(parse(full(567,321,start-180,5,2,CONTROL,UNKEY,EMPTY)),35);
        assert t.audio.size()==1&&!t.busy;
        return t;
    }
    static void reply(long start,boolean change)throws Exception{
        IaxCallTest t=released(start,false);
        try(IaxCall c=t.call){
            miniAt(t,start-40,9,175); // idle packet from before the new KEY
            miniAt(t,start+40,3,218);
            miniAt(t,start+20,2,220);
            miniAt(t,start+20,8,221);
            if(!change)miniAt(t,start,1,222);
            assert t.audio.size()==1&&c.canKey(222);
            c.accept(parse(full(567,321,start,6,2,CONTROL,KEY,EMPTY)),224);
            assert t.busy&&!c.canKey(224);
            miniAt(t,start-20,7,225); // late audio from the old burst
            if(change)c.accept(parse(full(567,321,start,7,2,VOICE,8,packet(1))),228);
            c.tick(300);
            assert t.audio.size()==4:"reply size "+t.audio.size();
            for(int k=1;k<4;k++)assert Arrays.equals(t.audio.get(k),
                (change?G711.ALAW:G711.ULAW).decode(packet(k))):"reply block "+k;
        }
    }
    static void longReply()throws Exception{
        for(long elapsed:new long[]{32768,65536,93000,132000}){
            long start=500+elapsed;
            IaxCallTest t=released(500,true);
            try(IaxCall c=t.call){
                int ack=t.keepAliveUntil(215+elapsed,6);
                c.accept(parse(full(567,321,start,6,ack,CONTROL,KEY,EMPTY)),215+elapsed);
                miniAt(t,start+20,2,218+elapsed);
                miniAt(t,start,1,220+elapsed);
                c.tick(300+elapsed);
                assert t.audio.size()==3:"long reply "+elapsed;
                assert Arrays.equals(t.audio.get(1),G711.ULAW.decode(packet(1)));
                assert Arrays.equals(t.audio.get(2),G711.ULAW.decode(packet(2)));
            }
        }
    }
    static void repeatedKey(long start)throws Exception{
        IaxCallTest t=released(start,false);
        try(IaxCall c=t.call){
            c.accept(parse(full(567,321,start,6,2,CONTROL,KEY,EMPTY)),200);
            miniAt(t,start,1,201);
            miniAt(t,start+40,3,242);
            long due=c.nextEvent();
            c.accept(parse(full(567,321,start+40,7,2,CONTROL,KEY,EMPTY)),243);
            assert c.nextEvent()==due&&t.busy;
            c.accept(parse(full(567,321,start+60,8,2,CONTROL,UNKEY,EMPTY)),260);
            miniAt(t,start+20,2,261);
            assert !t.busy&&t.audio.size()==4;
            for(int i=1;i<=3;i++)assert Arrays.equals(t.audio.get(i),G711.ULAW.decode(packet(i)));
        }
    }
    static void closing(long start,int delay,boolean next)throws Exception{
        IaxCallTest t=released(start,false);
        try(IaxCall c=t.call){
            c.accept(parse(full(567,321,start,6,2,CONTROL,KEY,EMPTY)),200);
            miniAt(t,start,1,201);
            miniAt(t,start+40,3,242);
            long due=c.nextEvent();
            assert due==287;
            c.accept(parse(full(567,321,start+60,7,2,CONTROL,UNKEY,EMPTY)),250);
            assert t.last().command(ACK);
            assert t.busy&&!c.canKey(250)&&c.nextEvent()==due&&t.audio.size()==2:"early unkey drained missing speech";
            c.accept(parse(full(567,321,start+61,8,2,CONTROL,UNKEY,EMPTY)),251);
            if(next)miniAt(t,start+100,4,252);
            assert c.nextEvent()==due;
            if(delay<45)miniAt(t,start+20,2,242+delay);
            else{
                c.tick(due-1);assert t.busy&&t.audio.size()==2;
                if(delay==45)c.tick(due);
                else miniAt(t,start+20,2,due+1);
            }
            assert !t.busy&&c.canKey(290)&&t.audio.size()==4;
            assert delay>=45?t.audio.get(2)[80]==0:Arrays.equals(t.audio.get(2),G711.ULAW.decode(packet(2)));
            assert Arrays.equals(t.audio.get(3),G711.ULAW.decode(packet(3)));
            miniAt(t,start+20,9,291);
            if(next){
                c.accept(parse(full(567,321,start+100,9,2,CONTROL,KEY,EMPTY)),300);
                assert t.busy&&t.audio.size()==5&&Arrays.equals(t.audio.get(4),G711.ULAW.decode(packet(4)));
                c.accept(parse(full(567,321,start+120,10,2,CONTROL,UNKEY,EMPTY)),320);
                assert !t.busy&&c.canKey(320):"gapless unkey delayed";
            }
        }
    }
    static void silentGap()throws Exception{
        IaxCallTest t=released(500,false);
        try(IaxCall c=t.call){
            long due=c.nextEvent();
            miniAt(t,500,1,70);
            assert c.nextEvent()==due&&c.canKey(71);
            c.accept(parse(full(567,321,500,6,2,CONTROL,KEY,EMPTY)),191);
            miniAt(t,520,2,195);
            c.tick(300);
            assert t.audio.size()==2&&Arrays.equals(t.audio.get(1),G711.ULAW.decode(packet(2)));
        }
        t=released(500,false);
        try(IaxCall c=t.call){
            miniAt(t,500,1,70);
            c.transmit(new short[160],72);c.release(92);
            c.accept(parse(full(567,321,500,6,2,CONTROL,KEY,EMPTY)),95);
            c.tick(200);
            assert t.audio.size()==1:"old packet leaked after local PTT";
        }
    }
    static void fullRefresh()throws Exception{
        IaxCallTest t=new IaxCallTest();t.setup(false,IaxCodec.ULAW);
        try(IaxCall c=t.call){
            t.from(3,t.keepAliveUntil(32730,3),IAX,PING,32730,EMPTY);
            c.transmit(new short[160],32740);
            assert !t.last().mini;
            c.transmit(new short[160],32760);
            assert t.last().mini;
            c.transmit(new short[160],32780);
            assert !t.last().mini&&t.last().time==32780;
        }
    }
    static void overlap()throws Exception{
        int cases=0;
        for(long base:new long[]{100,65515,0xfffffff0L})for(G711 law:G711.values())
        for(boolean queued:new boolean[]{false,true})for(int offset:new int[]{10,20,30,40})
        for(int size:new int[]{20,40,60,120}){
            IaxCallTest t=begin(base);
            try(IaxCall c=t.call){
                byte[] first=new byte[480],second=new byte[size*8];
                Arrays.fill(first,(byte)148);Arrays.fill(second,(byte)173);
                IaxFrame late=parse(mini(567,base+20+offset,second));
                if(queued)c.accept(late,21);
                c.accept(parse(full(567,321,base+20,4,2,VOICE,law.mask,first)),22);
                if(!queued)c.accept(late,23);
                miniAt(t,base+20+Math.max(60,offset+size),4,24);
                c.tick(90);
                int extra=Math.max(0,offset+size-60)*8;
                assert t.gaps==0&&t.audio.size()==(extra==0?3:4):"overlap "+offset+"/"+size+" "+t.audio.size();
                assert Arrays.equals(t.audio.get(1),law.decode(first));
                if(extra!=0)assert Arrays.equals(t.audio.get(2),law.decode(Arrays.copyOfRange(second,second.length-extra,second.length)));
                assert Arrays.equals(t.audio.get(t.audio.size()-1),law.decode(packet(4)));
                cases++;
            }
        }
        System.out.println("PASS "+cases+" G.711 partial and complete overlaps, both arrival orders and timestamp wraps");
    }
    static void interruptedQueue(boolean interrupted)throws Exception{
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            boolean[] valid={true};
            t.guard=()->valid[0];
            miniAt(t,140,2,20);
            valid[0]=!interrupted;
            t.guard=()->true;
            miniAt(t,120,1,25);
            miniAt(t,160,3,30);
            assert t.audio.size()==(interrupted?3:4):t.audio.size();
            assert Arrays.equals(t.audio.get(t.audio.size()-1),G711.ULAW.decode(packet(3)));
        }
    }
    static void playbackHandoff(boolean interrupted)throws Exception{
        boolean[] valid={true};
        IaxCallTest t=begin(100);
        try(IaxCall c=t.call){
            t.guard=()->valid[0];
            miniAt(t,120,1,20);
            valid[0]=!interrupted;
            t.guard=()->true;
            miniAt(t,160,3,30);
            c.tick(80);
            assert t.gaps==(interrupted?0:1):t.gaps;
            assert Arrays.equals(t.audio.get(t.audio.size()-1),G711.ULAW.decode(packet(3)));
        }
    }
    static void stalledDrain()throws Exception{
        for(boolean timer:new boolean[]{true,false})for(int age:new int[]{1194,1195,1199,1200,1220}){
            var t=begin(100);
            try(var c=t.call){
                miniAt(t,140,2,20);
                miniAt(t,160,3,40);
                assert t.audio.size()==1;
                if(timer)c.tick(20+age);
                else miniAt(t,180,4,20+age);
                // The sample used for pitch repair arrived five ms earlier.
                int count=1+(age<1195?1:0)+(age<1200?1:0)+(age<1220?1:0)+(timer?0:1);
                assert t.audio.size()==count:"IAX age "+age+" timer "+timer+" blocks "+t.audio.size();
                assert t.gaps==(age<1195?1:0);
                miniAt(t,200,5,21+age);
                c.tick(70+age);
                assert Arrays.equals(t.audio.get(t.audio.size()-1),G711.ULAW.decode(packet(5)));
                if(timer&&age>=1220)assert t.gaps==0:"Stale tail used to repair fresh speech";
            }
        }
        System.out.println("PASS IAX stalled timer and packet drain, mixed ages and fresh speech");
    }
    public static void main(String[] args)throws Exception{
        stalledDrain();
        playbackHandoff(false);playbackHandoff(true);
        interruptedQueue(false);interruptedQueue(true);
        for(long start:new long[]{100,65515,0xfffffff0L})readyAtTick(start);
        overlap();
        voicedLoss();
        for(long start:new long[]{100,65515,0xfffffff0L})lawSwitch(start);
        System.out.println("PASS IAX codec change before and after neighboring mini frames, both timestamp wraps");
        for(long start:new long[]{100,65515,0xfffffff0L}){
            opening(start,true,0);opening(start,false,10);opening(start,true,10);
        }
        for(long start:new long[]{500,65515,0xfffffff0L}){
            reply(start,false);reply(start,true);repeatedKey(start);
        }
        for(long start:new long[]{500,65515,0xfffffff0L})
            for(int delay=11;delay<=46;delay++)for(boolean next:new boolean[]{false,true})closing(start,delay,next);
        System.out.println("PASS 216 IAX end races with duplicate UNKEY, deadline, queued reply and both clock wraps");
        silentGap();longReply();
        System.out.println("PASS IAX next reply, late KEY and codec switch, stale speech rejection, local PTT and idle deadline");
        partialExpiry();
        System.out.println("PASS IAX delayed KEY, duplicate minis, independent opening packet expiry and timestamp wraps");
        lateFormat();resume();missingHeader();fullRefresh();
        System.out.println("PASS IAX long silence, mini timestamp recovery, orphan frames, delayed header, interruption and periodic full frames");
        order(100);order(65524);order(0xfffffff0L);loss();bounds();idle();
        System.out.println("PASS IAX jitter, duplicate, bounded loss, release, codec change and 16/32-bit wrap");
    }
}
