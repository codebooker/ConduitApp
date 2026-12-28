package local.relay.voice;

import java.util.*;

public final class P25OrderTest implements P25Stream.Sink {
    final P25 local=new P25("N0ABC",1234567,12345);
    final P25 peer=new P25("K1XYZ",7654321,12345);
    final P25Stream stream=new P25Stream(local,this);
    final List<Integer> received=new ArrayList<>();
    int ends;
    int replySource=peer.source;
    long now;
    int events;
    public void activity(){events++;}
    public void audio(int id,byte[] voice){
        assert id==(ends==0?peer.source:replySource);
        if(voice==null)ends++;
        else received.add(voice.length==0?-1:voice[0]&255);
    }
    void send(int seq,int corrupt){send(seq,corrupt,1);}
    void send(int seq,int corrupt,int duplicateDelay){
        byte[] voice=new byte[11];voice[0]=(byte)seq;
        byte[] packet=peer.packet(seq,voice);
        if(seq==corrupt){
            if(seq%18==4)Arrays.fill(packet,1,4,(byte)0);
            else packet[1]^=1;
        }
        P25.Frame f=P25.parse(packet,packet.length);
        stream.accept(f,now);
        stream.accept(f,now+duplicateDelay);
        now+=20;
    }
    void pair(int base,int swap,int corrupt){
        for(int k=0;k<18;k++){
            int offset=swap<0?k:k==swap?k+1:k==swap+1?k-1:k;
            send(base+offset,corrupt);
        }
    }
    void check(int swap,int corrupt){
        pair(0,-1,-1);
        pair(18,swap,corrupt);
        pair(36,-1,-1);
        stream.end();
        List<Integer> expected=new ArrayList<>();
        for(int i=0;i<54;i++)if(corrupt<0||i<18||i>=36)expected.add(i);
        if(!received.equals(expected)||ends!=(corrupt<0?1:2))
            throw new AssertionError("swap "+swap+" corrupt "+corrupt+" got "+received+" ends "+ends);
    }
    void timeouts(){
        for(int i=0;i<15;i++)send(i,-1);
        assert received.size()==15; // no delay for ordered metadata
        send(16,-1);
        assert received.size()==15&&stream.waitMillis(now)==25;
        stream.expire(now+24);
        assert received.size()==15;
        stream.expire(now+25);
        assert received.size()==17&&received.get(15)==-1&&received.get(16)==16;
        now+=26;
        send(15,-1);
        assert received.size()==17;
        stream.expire(now+583);
        assert ends==0;
        stream.expire(now+584);
        assert ends==1&&stream.waitMillis(now)==Long.MAX_VALUE;
        for(int i=0;i<15;i++)send(i,-1);
        send(16,-1);
        byte[] end=P25.end();
        stream.accept(P25.parse(end,end.length),now);
        assert ends==1&&stream.waitMillis(now)==25;
        stream.expire(now+24);assert ends==1;
        now+=25;stream.expire(now);
        assert ends==2&&received.size()==34&&received.get(32)==-1&&received.get(33)==16;
        send(1,-1);
        stream.end();
        pair(0,-1,-1);
        assert received.size()==52&&received.get(34)==0;
    }
    void duplicateTail(){
        for(int i=0;i<=16;i++)send(i,-1);
        now=425;send(16,-1);
        assert ends==0&&stream.waitMillis(426)==544:"delayed duplicate closed or prolonged voice";
        now=435;send(17,-1);
        stream.end();
        assert received.size()==18&&received.get(17)==17&&ends==1;
    }
    void deadlines(boolean ending,int delay){
        for(int i=0;i<17;i++)send(i,-1);
        byte[] packet=ending?P25.end():peer.packet(18,new byte[]{18,0,0,0,0,0,0,0,0,0,0});
        P25.Frame edge=P25.parse(packet,packet.length);
        stream.accept(edge,now);
        stream.accept(edge,now+delay/2);
        assert stream.waitMillis(now+delay/2)==45-delay/2;
        now+=delay;
        stream.expire(now);
        if(delay==45&&ending)assert ends==1;
        send(17,-1);
        if(!ending)for(int i=19;i<36;i++)send(i,-1);
        stream.end();
        assert ends==1;
        if(delay==45&&ending){assert received.size()==17;return;}
        assert received.size()==(ending?18:36);
        for(int i=0;i<received.size();i++)
            assert received.get(i)==(delay==45&&i==17?-1:i):received;
    }
    void cross(boolean ending){
        for(int i=0;i<17;i++)send(i,-1);
        byte[] end=P25.end();
        if(ending)stream.accept(P25.parse(end,end.length),now);
        else send(18,-1);
        send(17,-1);
        if(!ending)for(int i=19;i<36;i++)send(i,-1);
        stream.accept(P25.parse(end,end.length),now);
        int n=ending?18:36;
        assert ends==1&&received.size()==n:received;
        for(int i=0;i<n;i++)assert received.get(i)==i:received;
    }
    void twoAhead(int late,int corrupt){
        for(int n=0;n<18;n++){
            if(n==late)continue;
            send(n,corrupt);
            if(n==late+2)send(late,corrupt);
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"late slot "+late+" recovered "+received.size()+"/18 "+received;
        for(int n=0;n<18;n++)assert received.get(n)==n:received;
        assert ends==1;
    }
    void batches(int size,int jitter,int corrupt){
        for(int i=0;i<108;i++){
            now=i/size*size*20+((i/size)%2)*jitter;
            send(i,corrupt,0);
        }
        stream.end();
        List<Integer> expected=new ArrayList<>();
        for(int i=0;i<108;i++)if(corrupt<0||i/18!=corrupt/18)expected.add(i);
        assert received.equals(expected):size+" per burst, "+jitter+" ms extra, got "+received.size()+" of "+expected.size();
        assert ends==(corrupt<0?1:2):ends;
        assert stream.stats.accepted==(corrupt<0?6:5)&&stream.stats.incomplete==0;
        assert stream.stats.rejected==(corrupt<0?0:1);
        if(size==9)assert stream.stats.grouped==6;
        if(size==1)assert stream.stats.grouped==0;
    }
    void lateInBurst(int late,int corrupt,int delay){
        for(int i=0;i<18;i++){
            now=(i/9)*180;
            if(i!=late)send(i,corrupt,0);
            if(i%9==8&&i/9==late/9){now=i/9*180+delay;send(late,corrupt,0);}
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"slot "+late+" delayed "+delay+" ms "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:"slot "+late+" delay "+delay+" "+received;
        assert ends==1;
    }
    void burstCopy(int late,int copy,int corrupt){
        for(int i=0;i<18;i++){
            now=i/9*180+(i>late+1&&i/9==late/9?3:0);
            if(i==late)continue;
            send(i,corrupt,0);
            if(i==late+1){
                now=i/9*180+1;send(copy,corrupt,0);
                now=i/9*180+2;send(late,corrupt,0);
            }
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"gap "+late+" copy "+copy+" got "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
    }
    void delayedCopy(int late,int back,int corrupt){
        for(int i=0;i<late;i++)send(i,corrupt);
        send(late+1,corrupt);
        send(late-back,corrupt);
        send(late,corrupt);
        for(int i=late+2;i<18;i++)send(i,corrupt);
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"late "+late+" duplicate "+(late-back)+" got "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
        assert ends==1;
    }
    void tailOrder(int a,int b,int c,int d,int spacing){
        for(int i=0;i<=14;i++)send(i,-1);
        for(int k:new int[]{a,b,c,d}){
            byte[] voice=new byte[11];voice[0]=(byte)k;
            byte[] wire=k==18?P25.end():peer.packet(k,voice);
            P25.Frame f=P25.parse(wire,wire.length);
            stream.accept(f,now);
            stream.accept(f,now+1);
            now+=spacing;
        }
        stream.expire(now+50);
        assert received.size()==18&&ends==1:"order "+a+" "+b+" "+c+" "+d+" got "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
        assert !stream.active()&&stream.stats.accepted==1&&stream.stats.incomplete==0:stream.stats.summary();
    }
    void rapidReturn(int after,int stale){
        for(int i=0;i<15;i++)send(i,-1);
        byte[] end=P25.end();
        stream.accept(P25.parse(end,end.length),now);
        for(int i=0;i<18;i++){
            long stamp=320+i;
            now=stamp;send(i+18,-1,0);
            if(i==after){now=stamp;send(stale,-1,0);}
        }
        stream.accept(P25.parse(end,end.length),340);
        assert ends==2&&received.size()==33:"stale "+stale+" after "+after+" "+received;
        for(int k=0;k<33;k++)assert received.get(k)==(k<15?k:k+3):received;
    }
    static void permutations(){
        for(int a=15;a<=18;a++)for(int b=15;b<=18;b++)for(int c=15;c<=18;c++){
            if(a==b||a==c||b==c)continue;
            for(int spacing:new int[]{2,8,14})
                new P25OrderTest().tailOrder(a,b,c,66-a-b-c,spacing);
        }
        System.out.println("PASS P25 72 final speech and end marker orders including duplicates");
    }
    void incompleteKinds(){
        byte[] packet=P25.end();
        P25.Frame end=P25.parse(packet,packet.length);
        for(int i=0;i<10;i++)send(i,-1);
        stream.accept(end,now);
        for(int i=5;i<18;i++)send(i,-1);
        stream.accept(end,now);
        for(int i=0;i<18;i++)if(i!=3)send(i,-1);
        stream.accept(end,now);
        for(int i=0;i<6;i++)send(i,-1);
        stream.expire(now+700);
        P25Stream.Stats s=stream.stats;
        assert s.shortFrames==10:s.shortFrames;
        assert s.incomplete==4&&s.shortEnds==1&&s.partialStarts==1&&s.gaps==2:s.detail();
        assert s.accepted==0&&received.isEmpty()&&ends==0;
        System.out.println("PASS P25 short end, missing start, internal loss and timeout classified without unverified playback");
    }
    void shiftedBurst(int start,int ahead,int delay,int corrupt){
        // A network burst can straddle the midpoint of a voice block.
        // Deliver any of its nine packets first, then the others in order.
        for(int i=0;i<18;i++){
            now=i<start?(i<start-9?0:180):180+delay+(i>=start+9?180:0);
            if(i==start)send(start+ahead,corrupt,0);
            if(i!=start+ahead)send(i,corrupt,0);
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert stream.stats.grouped==1:"missed burst at "+start+" ahead "+ahead+" delay "+delay;
        assert received.size()==18:"burst starts "+start+" ahead "+ahead+" delay "+delay+" got "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
        assert ends==1;
    }
    void afterBurst(int copy,int delay,int corrupt){
        for(int i=0;i<18;i++){
            now=i/9*180;
            send(i,corrupt,0);
            if(i==8){now=delay;send(copy,corrupt,0);}
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"duplicate slot "+copy+" after "+delay+" ms "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
        assert ends==1&&stream.stats.incomplete==0;
    }
    void splitLoss(int stop,int first,int delay,int corrupt,boolean explicitEnd){
        for(int i=0;i<=stop;i++){now=0;send(i,corrupt,0);}
        now=delay;send(first,corrupt,0);
        for(int i=9;i<18;i++)if(i!=first){now=delay+1+i-9;send(i,corrupt,0);}
        if(explicitEnd){
            byte[] end=P25.end();
            stream.accept(P25.parse(end,end.length),delay+10);
        }else{
            assert stream.waitMillis(delay+10)==35;
            stream.expire(delay+45);
        }
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18&&ends==1:"last "+stop+" first "+first+" delay "+delay+" "+received;
        for(int i=0;i<18;i++)assert received.get(i)==(i>stop&&i<9?-1:i):received;
    }
    void staleBurst(int delay,boolean partial,int first){
        for(int i=0;i<=8;i++){
            if(partial&&i==5)continue;
            now=0;send(i,-1,0);
        }
        stream.expire(45);
        now=delay;send(first,-1,0);
        for(int i=9;i<18;i++)if(i!=first){now=delay;send(i,-1,0);}
        stream.end();
        assert received.isEmpty():"accepted old header at "+delay;
    }
    void groupedEnd(int mask,int delay,boolean reverse){
        for(int i=0;i<18;i++){
            if(i>=15&&(mask&(1<<(i-15)))!=0)continue;
            now=i/9*180;send(i,-1,0);
        }
        byte[] wire=P25.end();
        stream.accept(P25.parse(wire,wire.length),181);
        stream.accept(P25.parse(wire,wire.length),222);
        for(int n=0;n<3;n++){
            int k=reverse?2-n:n;
            if((mask&(1<<k))!=0){now=180+delay;send(15+k,-1,0);}
        }
        stream.expire(270);
        assert ends==1&&received.size()==18:mask+" delay "+delay+" "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
    }
    void burstDeadline(int late,boolean end){
        int base=late<9?0:180;
        for(int i=0;i<(late<9?9:18);i++){
            if(i==late)continue;
            now=i/9*180;send(i,-1,0);
        }
        assert stream.waitMillis(base)==90:late;
        now=base+40;send(late<9?8:17,-1,0);
        assert stream.waitMillis(base+40)==50;
        if(end){
            byte[] wire=P25.end();
            stream.accept(P25.parse(wire,wire.length),base+41);
            stream.expire(base+45);
            if(late>=15){
                assert stream.waitMillis(base+45)==45;
                stream.expire(base+90);
            }
            assert !stream.active();
        }else{
            stream.expire(base+89);
            assert stream.waitMillis(base+89)==1;
            stream.expire(base+90);
        }
        if(late==2||late==14){
            assert received.isEmpty();
        }else{
            assert received.size()==18&&received.get(late)==-1;
        }
        stream.end();
    }
    void staggered(int late,int next,int delay,int corrupt){
        // A late control word in the first batch must not shrink the
        // available repair time for the second batch.
        for(int k=0;k<9;k++)if(k!=late){now=0;send(k,corrupt,0);}
        now=delay;send(late,corrupt,0);
        for(int k=9;k<18;k++)if(k!=14){now=next;send(k,corrupt,0);}
        now=next+65;send(14,corrupt,0);
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18:"first "+late+" next "+next+" late "+delay+" "+received;
        for(int i=0;i<18;i++)assert received.get(i)==i:received;
    }
    void mixedLoss(int lost,int late,int delay,int spacing,int corrupt){
        for(int k=0;k<9;k++)if(k!=lost){now=0;send(k,corrupt,0);}
        stream.expire(90);
        for(int k=9;k<18;k++)if(k!=late){now=spacing;send(k,corrupt,0);}
        stream.expire(spacing+45);
        now=spacing+delay;send(late,corrupt,0);
        stream.expire(spacing+90);
        stream.end();
        if(corrupt>=0||late==14&&delay>=90){assert received.isEmpty():received;return;}
        int start=lost==0?1:0;
        String context="lost "+lost+" late "+late+" delay "+delay+" spacing "+spacing+" "+received;
        assert received.size()==18-start&&ends==1:context;
        for(int i=start;i<18;i++)assert received.get(i-start)==(i==lost||i==late&&delay>=90?-1:i):context;
    }
    void mixedTrace(){
        Random random=new Random(283);
        int[] losses={0,1,5,6,7,8};
        int index=0,offered=0;
        for(int block=0;block<3000;block++){
            int lost=random.nextInt(8)==0?losses[random.nextInt(6)]:-1;
            int late=random.nextInt(4)==0?9+random.nextInt(8):-1;
            for(int burst=0;burst<2;burst++){
                long start=block*360L+burst*180+random.nextInt(21);
                List<Integer> order=new ArrayList<>();
                for(int k=burst*9;k<burst*9+9;k++)if(k!=lost&&k!=late)order.add(k);
                Collections.shuffle(order,random);
                if(burst==1&&late>=0)order.add(late);
                for(int k:order){
                    int seq=block*18+k;
                    byte[] voice=new byte[11];voice[0]=(byte)seq;voice[1]=(byte)(seq>>8);
                    byte[] wire=peer.packet(seq,voice);
                    P25.Frame f=P25.parse(wire,wire.length);
                    now=start+(k==late?50+random.nextInt(32):0);
                    stream.accept(f,now);offered++;
                    if(random.nextInt(10)==0)stream.accept(f,now);
                }
                stream.expire(start+100);
            }
            assert received.size()==index+18:"block "+block;
            for(int i=0;i<18;i++,index++)assert received.get(index)==(i==lost?-1:index&255):index;
        }
        stream.end();
        assert ends==1&&stream.stats.accepted==3000&&stream.stats.incomplete==0;
        System.out.println("PASS P25 3000 blocks, "+offered+" ordered words, "+(index-offered)+" injected losses and one end");
    }
    void overlappingLoss(boolean cross,int corrupt){
        int lost=cross?17:9;
        int late=cross?20:14;
        int size=cross?36:18;
        for(int i=0;i<size;i++){
            if(i==lost||i==late)continue;
            now=i==1?8:i*20;
            if(i==late+1)now=cross?435:285;
            send(i,corrupt,0);
            if(i==late+1){
                now=cross?452:293;
                send(late,corrupt,0);
            }
        }
        stream.expire(1800);
        int expected=corrupt<0?size:size-18;
        assert received.size()==expected:received;
        for(int i=0;i<expected;i++)assert received.get(i)==(i==lost?-1:i):received;
        assert ends==(expected>0?1:0);
    }
    void overlappingEnd(int first,int delta,int bad,boolean early){
        for(int i=0;i<14;i++){
            now=i==1?8:i*20;
            send(i,bad,0);
        }
        now=320;send(16,bad,0);
        now=335;send(14,bad,0);
        if(early){now=358;send(18+first,bad,0);}
        byte[] wire=P25.end();
        P25.Frame end=P25.parse(wire,wire.length);
        stream.accept(end,360);
        stream.accept(end,364);
        now=385;send(15,bad,0);
        if(!early){now=390;send(18+first,bad,0);}
        stream.accept(end,394);
        if(delta>55)for(int j=0;j<first;j++){now=415+j;send(18+j,bad,0);}
        now=360+delta;send(17,bad,0);
        for(int i=18;i<36;i++)if(i!=18+first&&!(delta>55&&i<18+first)){
            now=(delta>55?451:408)+(i-18)*20;
            send(i,bad,0);
        }
        stream.accept(end,820);
        stream.expire(1550);
        int tail=delta<90?18:17;
        assert received.size()==tail+(bad<0?18:0):first+" "+delta+" "+bad+" "+received;
        assert ends==(bad<0?2:1);
        for(int i=0;i<received.size();i++)assert received.get(i)==(i<tail?i:i+18-tail):received;
    }
    void pacedEnd(int missing,int delay){
        for(int i=0;i<18;i++){
            if(i==missing)continue;
            now=i<9?7*i:150+20*(i-9);
            send(i,-1,0);
        }
        byte[] wire=P25.end();
        P25.Frame end=P25.parse(wire,wire.length);
        stream.accept(end,300);
        stream.accept(end,311);
        now=(missing==17?300:150+20*(missing+1-9))+delay;
        send(missing,-1,0);
        stream.expire(400);
        assert ends==1:ends;
        assert received.contains(missing)==(delay<90):missing+" at "+delay+" "+received;
        if(delay<90)assert received.size()==18:received;
    }
    void midpointGap(int missing,int delay,int corrupt){
        for(int i=0;i<missing;i++)send(i,corrupt,0);
        long base=now;
        send(missing+1,corrupt,0);
        send(missing+2,corrupt,0);
        assert stream.waitMillis(now)==50:"midpoint gap shortened at "+missing;
        now=base+delay;
        send(missing,corrupt,0);
        for(int i=missing+3;i<18;i++)send(i,corrupt,0);
        stream.end();
        if(corrupt>=0){assert received.isEmpty():received;return;}
        assert received.size()==18&&ends==1:received;
        for(int i=0;i<18;i++)assert received.get(i)==(delay>=90&&i==missing?-1:i):received;
    }
    void replyGap(int missing,int delay,int bad){
        for(int i=0;i<17;i++){
            now=i==1?8:i*20;
            send(i,-1,0);
        }
        byte[] end=P25.end();
        stream.accept(P25.parse(end,end.length),360);
        // The opening starts well before the first evidence of a hole.
        for(int k=0;k<missing;k++){now=370+k*12;send(18+k,bad,0);}
        now=418;send(19+missing,bad,0);
        now=424;send(17,-1,0);
        assert stream.waitMillis(424)==84:"reply deadline anchored to the opening";
        now=435;send(19+missing,bad,0);
        assert stream.waitMillis(435)==73:"duplicate moved reply deadline";
        now=418+delay;send(18+missing,bad,0);
        for(int i=20+missing;i<36;i++)send(i,bad,0);
        stream.accept(P25.parse(end,end.length),now);
        stream.expire(now+700);
        boolean ok=bad<0&&(delay<90||missing==1);
        assert ends==(ok?2:1)&&received.size()==(ok?36:18):received;
        for(int i=0;i<received.size();i++)
            assert received.get(i)==(delay>=90&&i==18+missing?-1:i):received;
    }
    void afterEndMarker(){
        for(int i=0;i<14;i++)send(i,-1);
        now=320;send(16,-1);
        byte[] wire=P25.end();
        stream.accept(P25.parse(wire,wire.length),360);
        now=361;send(14,-1);
        now=370;send(15,-1);
        now=390;send(17,-1);
        stream.expire(1200);
        assert received.isEmpty()&&ends==0;
    }
    void lateEnd(boolean queued,int first,int bad){
        for(int i=0;i<(queued?17:18);i++)send(i,-1);
        now=380;
        send(18+first,bad,0);
        byte[] wire=P25.end();
        P25.Frame end=P25.parse(wire,wire.length);
        stream.accept(end,385);
        stream.accept(end,386);
        if(queued){
            assert ends==0&&stream.waitMillis(386)==39;
            now=389;send(17,-1,0);
        }
        assert ends==1;
        for(int i=18;i<36;i++){
            if(i==18+first)continue;
            now=390+(i-18)*20;
            send(i,bad,0);
        }
        stream.accept(end,760);
        stream.expire(1450);
        int previous=18;
        assert received.size()==previous+(bad<0?18:0):first+" "+queued+" "+bad+" "+received;
        for(int i=0;i<received.size();i++)assert received.get(i)==(i<previous?i:i+18-previous);
        assert ends==(bad<0?2:1);
    }
    static void delayedMarker(int bad,int first){
        P25 a=new P25("N0ABC",1234567,12345),b=new P25("K1XYZ",7654321,12345);
        List<Integer> words=new ArrayList<>();
        P25Stream rx=new P25Stream(new P25("N1ABC",2345678,12345),new P25Stream.Sink(){
            public void activity(){}
            public void audio(int id,byte[] payload){
                if(payload==null){words.add(-1);return;}
                assert payload.length==11;
                int n=payload[0]&255;
                assert id==(n<18?a:b).source;
                words.add(n);
            }
        });
        // The following opening beats the previous algorithm marker.
        // Give each speaker one block, including a delayed duplicate.
        int[] order={0,1,2,3,4,5,6,7,8,9,10,11,12,13,18+first,14,16,15,17};
        for(int j=0;j<37;j++){
            int i=j<19?order[j]:j-1;
            if(j>=19&&i==18+first)continue;
            byte[] word=new byte[11];word[0]=(byte)i;
            byte[] wire=(i<18?a:b).packet(i,word);
            if(i==bad)wire[1]^=1;
            P25.Frame frame=P25.parse(wire,wire.length);
            long edge=360+first*20L;
            long time=j<14?(j==1?8:j*20+60):j<19?edge+2*(j-14):edge+10+(j-19)*20;
            rx.accept(frame,time);
            rx.accept(frame,time+1);
        }
        rx.expire(1500);
        List<Integer> expected=new ArrayList<>();
        for(int i=0;i<36;i++)if(bad<0||bad/18!=i/18){
            expected.add(i);
            if(i%18==17)expected.add(-1);
        }
        assert words.equals(expected):bad+" "+first+" "+words;
    }
    static void queuedHandoff(boolean lateMarker,int bad){
        P25 a=new P25("N0ABC",1234567,12345),b=new P25("K1XYZ",7654321,12345);
        List<Integer> words=new ArrayList<>();
        P25Stream rx=new P25Stream(new P25("N1ABC",2345678,12345),new P25Stream.Sink(){
            public void activity(){}
            public void audio(int id,byte[] payload){
                if(payload==null)return;
                assert payload.length==11:words;
                int n=payload[0]&255;
                assert id==(n<18?a:b).source;
                words.add(n);
            }
        });
        // Arrival time by slot. Either the next opening overtakes slot 14,
        // or reply slot 9 overtakes slot 7 while the old tail is queued.
        int[] times=lateMarker?
            new int[]{4,103,114,139,84,179,155,225,180,255,211,307,247,262,367,300,393,375,
                      362,434,408,486}:
            new int[]{61,72,113,153,181,154,185,175,217,240,233,273,277,316,316,325,413,444,
                      469,413,484,444,548,483,570,594,544,574,639,600,629,687,669,690,750,730};
        TreeMap<Integer,Integer> order=new TreeMap<>();
        for(int i=0;i<36;i++)order.put(100*(i<times.length?times[i]:20*i+60)+i,i);
        for(Map.Entry<Integer,Integer> e:order.entrySet()){
            int i=e.getValue();
            byte[] word=new byte[11];word[0]=(byte)i;
            byte[] wire=(i<18?a:b).packet(i,word);
            if(i==bad)wire[1]^=1;
            rx.accept(P25.parse(wire,wire.length),e.getKey()/100);
        }
        rx.expire(1500);
        List<Integer> expected=new ArrayList<>();
        for(int i=0;i<36;i++)if(bad<0||bad/18!=i/18)expected.add(i);
        assert words.equals(expected):lateMarker+" "+bad+" "+words;
    }
    static void alternating(Random random){
        P25[] callers={new P25("N0ABC",1234567,12345),new P25("K1XYZ",7654321,12345)};
        class Check implements P25Stream.Sink {
            int words,ends;
            public void activity(){}
            public void audio(int id,byte[] word){
                assert id==callers[ends%2].source;
                if(word==null){
                    ends++;
                    assert words==18*ends;
                }else{
                    assert word.length==11&&(word[0]&255)==words;
                    words++;
                }
            }
        }
        Check sink=new Check();
        P25Stream rx=new P25Stream(new P25("N1ABC",2345678,12345),sink);
        TreeMap<Long,Integer> queue=new TreeMap<>();
        for(int i=0;i<90;i++)queue.put((20L*i+random.nextInt(66))*100+i,i);
        for(Map.Entry<Long,Integer> entry:queue.entrySet()){
            int i=entry.getValue();
            byte[] word=new byte[11];word[0]=(byte)i;
            byte[] wire=callers[(i/18)%2].packet(i,word);
            P25.Frame frame=P25.parse(wire,wire.length);
            rx.accept(frame,entry.getKey()/100);
            rx.accept(frame,entry.getKey()/100);
        }
        rx.end();
        assert sink.ends==5&&sink.words==90;
    }
    void spacedCall(Random random,int corrupt){
        // Five consecutive blocks, delayed independently and duplicated.
        // Every word carries its absolute position, including at rollover.
        TreeMap<Long,Integer> arrivals=new TreeMap<>();
        for(int i=0;i<90;i++)arrivals.put((i*20L+random.nextInt(66))*100+i,i);
        for(Map.Entry<Long,Integer> event:arrivals.entrySet()){
            now=event.getKey()/100;
            send(event.getValue(),corrupt,0);
        }
        stream.end();
        int n=0;
        for(int i=0;i<90;i++){
            if(corrupt>=0&&i/18==corrupt/18)continue;
            assert n<received.size()&&received.get(n)==i:i+" "+corrupt+" "+arrivals+" "+received;
            n++;
        }
        assert received.size()==n&&ends==(corrupt<0?1:2):received;
    }
    void openingLoss(int lost,int late,int delay,int bad){
        for(int i=0;i<=late+1;i++)if(i!=lost&&i!=late){
            now=i==late+1?75:i*10;send(i,bad,0);
        }
        stream.expire(lost==0?100:110);
        assert stream.waitMillis(110)==55:"younger opening gap lost its deadline";
        now=75+delay;send(late,bad,0);
        for(int k=late+2;k<18;k++)send(k,bad,0);
        stream.end();
        if(bad>=0){assert received.isEmpty():received;return;}
        int start=lost==0?1:0;
        assert received.size()==18-start&&ends==1:received;
        for(int k=start;k<18;k++)assert received.get(k-start)==(k==lost?-1:k):received;
    }
    void endAfterLoss(int lost,int late,int delay,int bad){
        for(int i=0;i<=16;i++)if(i!=lost&&i!=late){
            now=i==1?5:i*20;send(i,bad,0);
        }
        byte[] stop=P25.end();
        if(late!=17){now=322;send(17,bad,0);}
        long end=325,anchor=late==17?end:late==16?322:320;
        stream.accept(P25.parse(stop,stop.length),end);
        stream.accept(P25.parse(stop,stop.length),end+1);
        if(late<0){
            assert ends==1&&received.size()==18:"complete tail delayed";
            return;
        }
        if(bad<0)assert stream.waitMillis(end)==anchor+90-end:"stale END deadline";
        now=anchor+delay;send(late,bad,0);
        stream.expire(1200);
        if(bad>=0){assert received.isEmpty():received;return;}
        int count=delay==90&&late==17?17:18;
        assert received.size()==count&&ends==1:received;
        for(int k=0;k<count;k++)assert received.get(k)==(k==lost||delay==90&&k==late?-1:k):received;
    }
    // END has no sequence. A reply can precede it or arrive just after
    // it, while slot 17 from the prior station is still in flight.
    static void quickReplies(){
        int cases=0,missed=0;
        P25 a=new P25("K1XYZ",7654321,12345),b=new P25("W1XYZ",2345678,12345);
        byte[] wire=P25.end();
        P25.Frame end=P25.parse(wire,wire.length);
        for(boolean early:new boolean[]{false,true})for(int first=0;first<3;first++)
        for(int delay=6;delay<=45;delay++)for(int bad:new int[]{-1,20,21,22,32}){
            List<Integer> order=new ArrayList<>();
            P25Stream rx=new P25Stream(new P25("N0ABC",1234567,12345),new P25Stream.Sink(){
                public void activity(){}
                public void audio(int source,byte[] payload){
                    if(payload==null){order.add(-source);return;}
                    assert payload.length==11:"unexpected padding "+order;
                    int marker=payload[0]&255;
                    assert source==(marker<18?a.source:b.source):"wrong caller "+marker;
                    order.add(marker);
                }
            });
            P25.Frame[] words=new P25.Frame[36];
            for(int i=0;i<36;i++){
                byte[] imbe=new byte[11];imbe[0]=(byte)i;
                byte[] record=(i<18?a:b).packet(i,imbe);
                if(i==bad){
                    if(i==22)Arrays.fill(record,1,4,(byte)0);
                    else record[1]^=1;
                }
                words[i]=P25.parse(record,record.length);
            }
            for(int i=0;i<17;i++)rx.accept(words[i],i*20);
            rx.accept(early?words[18+first]:end,360);
            rx.accept(early?end:words[18+first],361);
            rx.accept(end,362);
            for(int i=0;i<3;i++)if(i!=first)rx.accept(words[18+i],363+i);
            rx.accept(words[17],360+delay);
            for(int i=21;i<36;i++)rx.accept(words[i],420+(i-21)*20);
            rx.accept(end,730);
            rx.expire(1500);
            List<Integer> expected=new ArrayList<>();
            for(int i=0;i<(delay<45?18:17);i++)expected.add(i);
            expected.add(-a.source);
            if(bad<0){
                for(int i=18;i<36;i++)expected.add(i);
                expected.add(-b.source);
            }
            if(!order.equals(expected))missed++;
            cases++;
        }
        assert missed==0:missed+" incorrect P25 handoffs of "+cases;
        System.out.println("PASS "+cases+" P25 rapid replies across END, bounded final voice, exact caller and fresh validation");
    }
    void expiredTail(int prefix,int delay,boolean timerFirst,int late){
        P25 reply=new P25("W1XYZ",2345678,12345);
        replySource=reply.source;
        for(int i=0;i<17;i++)send(i,-1);
        byte[] wire=P25.end();
        stream.accept(P25.parse(wire,wire.length),340);
        long expiry=340+stream.waitMillis(340);
        for(int i=0;i<prefix;i++){now=345+i;send(18+i,-1,0);}
        if(timerFirst)stream.expire(expiry);
        now=expiry+delay;send(late,-1,0);
        for(int i=prefix;i<18;i++){
            byte[] voice=new byte[11];voice[0]=(byte)(18+i);
            byte[] packet=reply.packet(i,voice);
            stream.accept(P25.parse(packet,packet.length),expiry+delay+5);
        }
        stream.end();
        List<Integer> expected=new ArrayList<>();
        for(int i=0;i<36;i++)if(i!=17)expected.add(i);
        assert received.equals(expected)&&ends==2:prefix+" "+delay+" "+timerFirst+" "+received;
    }
    static void afterComplete(){
        for(int prefix=0;prefix<=9;prefix++)for(int slot=14;slot<=17;slot++)
        for(boolean change:new boolean[]{false,true})for(boolean missing:new boolean[]{false,true}){
            P25OrderTest t=new P25OrderTest();
            P25 sender=change?new P25("N2ABC",3456789,12345):t.peer;
            t.replySource=sender.source;
            for(int n=0;n<36;n++){
                if(n==18+prefix){
                    byte[] old=t.peer.packet(slot,new byte[]{(byte)slot,0,0,0,0,0,0,0,0,0,0});
                    t.stream.accept(P25.parse(old,old.length),40);
                }
                if(missing&&n==32)continue;
                byte[] packet=(n<18?t.peer:sender).packet(n,new byte[]{(byte)n,0,0,0,0,0,0,0,0,0,0});
                t.stream.accept(P25.parse(packet,packet.length),n<18?0:n<18+prefix?10:50+(n-18)*10);
            }
            t.stream.expire(450);
            assert t.received.size()==(missing?18:36):prefix+" "+slot+" "+missing+" "+t.received;
            for(int i=0;i<t.received.size();i++)assert t.received.get(i)==i:prefix+" "+slot+" "+t.received;
            if(!missing)assert t.ends==(change?1:0);
        }
        System.out.println("PASS 160 P25 delayed duplicates across caller changes and missing markers");
    }
    static void lateAfterEnd(){
        P25 old=new P25("N2ABC",3456789,12345);
        for(int count:new int[]{0,12,14})for(int prefix=0;prefix<=8;prefix++)
        for(int slot=14;slot<=17;slot++)for(boolean missing:new boolean[]{false,true}){
            P25OrderTest t=new P25OrderTest();
            for(int i=0;i<count;i++)t.word(old,i,0);
            byte[] end=P25.end();
            t.stream.accept(P25.parse(end,end.length),10);
            for(int i=0;i<prefix;i++)t.word(t.peer,i,20);
            int before=t.events;
            t.word(old,slot,30);
            assert t.events==before:count+" "+prefix+" "+slot;
            for(int i=prefix;i<18;i++)if(!missing||i!=14)t.word(t.peer,i,40);
            t.stream.expire(500);
            assert t.received.size()==(missing?0:18):count+" "+prefix+" "+slot+" "+t.received;
            for(int i=0;i<t.received.size();i++)assert t.received.get(i)==i;
        }
    }
    void word(P25 from,int i,long at){
        byte[] voice=new byte[11];
        voice[0]=(byte)(from==peer?i:100+i);
        byte[] packet=from.packet(i,voice);
        stream.accept(P25.parse(packet,packet.length),at);
    }
    // Arrival times by slot, followed by END. Each trace has a valid
    // marker before END, but still has voice in flight on both sides.
    static void pacedTail(int... at){
        Integer[] order=new Integer[19];
        for(int i=0;i<19;i++)order[i]=i;
        Arrays.sort(order,Comparator.comparingInt(i->at[i]));
        for(int bad:new int[]{-1,2,3,4,14}){
            P25OrderTest t=new P25OrderTest();
            for(int i:order){
                t.now=at[i];
                if(i==18){
                    byte[] end=P25.end();
                    t.stream.accept(P25.parse(end,end.length),t.now);
                }else if(i==bad)t.send(i,bad,0);
                else t.word(t.peer,i,t.now);
            }
            t.stream.expire(600);
            assert t.received.size()==(bad<0?18:0):Arrays.toString(at)+" "+bad+" "+t.received;
            assert t.ends==(bad<0?1:0);
            for(int i=0;i<t.received.size();i++)assert t.received.get(i)==i:t.received;
        }
    }
    void earlyReplyAfterQueuedOpening(boolean endFirst){
        int[] at={51,73,96,145,112,147,206,148,246,263,221,306,245,320,350,305,407,344};
        for(int i:new int[]{0,1,2,4,3,5,7,6,10,12,8,9,15,11,13,17,14})word(peer,i,at[i]);
        P25 reply=new P25("N2ABC",3456789,12345);
        replySource=reply.source;
        word(reply,0,393);
        byte[] end=P25.end();
        if(!endFirst)word(peer,16,407);
        stream.accept(P25.parse(end,end.length),endFirst?393:408);
        if(endFirst)word(peer,16,407);
        for(int i=1;i<18;i++)word(reply,i,420+20*i);
        stream.expire(1200);
        stream.end();
        assert ends==2&&received.size()==36:received;
        for(int i=0;i<36;i++)assert received.get(i)==(i<18?i:100+i-18):received;
    }
    static void firstBatchDuplicates(){
        int cases=0;
        for(int missing=10;missing<=16;missing++)for(int slot=5;slot<=8;slot++)
        for(int delay:new int[]{0,12,40}){
            P25OrderTest t=new P25OrderTest();
            for(int i=0;i<18;i++)if(i!=missing)t.word(t.peer,i,i<9?0:180);
            long at=180+delay,wait=t.stream.waitMillis(at);
            int before=t.events;
            t.word(t.peer,slot,at);
            assert t.stream.waitMillis(at)==wait:"changed gap timer";
            t.word(t.peer,missing,at+1);
            t.stream.expire(500);
            assert t.received.size()==18:missing+" "+slot+" "+delay+" "+t.received;
            for(int i=0;i<18;i++)assert t.received.get(i)==i:missing+" "+slot+" "+delay+" "+t.received;
            assert t.events==before+1&&wait>1:"duplicate activity during second batch";
            cases++;
        }
        System.out.println("PASS "+cases+" P25 first-batch duplicates while recovering a second-batch gap");
    }
    public static void main(String[] args){
        firstBatchDuplicates();
        for(int slot=15;slot<=16;slot++)for(int prefix=0;prefix<=8;prefix++)
        for(boolean change:new boolean[]{false,true}){
            P25OrderTest t=new P25OrderTest();
            P25 sender=change?new P25("N2ABC",3456789,12345):t.peer;
            t.replySource=sender.source;
            for(int n=0;n<18;n++)if(n!=slot)t.word(t.peer,n,0);
            t.stream.expire(101);
            assert t.received.size()==18&&t.received.get(slot)==-1:t.received;
            for(int n=0;n<prefix;n++)t.word(sender,n+18,105);
            int before=t.events;
            t.word(t.peer,slot,110);
            assert t.events==before:slot+" "+prefix+" late activity";
            for(int n=prefix;n<18;n++)t.word(sender,n+18,115);
            t.stream.expire(450);
            assert t.received.size()==36:slot+" "+prefix+" "+t.received;
            for(int n=18;n<36;n++)assert t.received.get(n)==(change?100+n:n):slot+" "+prefix+" "+t.received;
        }
        System.out.println("PASS 36 expired P25 slots without END");
        for(boolean lateMarker:new boolean[]{true,false})
            for(int bad:new int[]{-1,2,3,14,20,21,32})queuedHandoff(lateMarker,bad);
        new P25OrderTest().earlyReplyAfterQueuedOpening(true);
        new P25OrderTest().earlyReplyAfterQueuedOpening(false);
        pacedTail(13,51,63,73,104,115,129,152,168,186,207,290,242,329,291,364,387,343,390);
        pacedTail(6,22,41,63,90,112,139,154,176,186,223,285,240,290,335,362,346,356,366);
        // END crosses the burst deadline, slot 8 is queued behind 12,
        // and the first sign of jitter is a jump from 11 to 14.
        pacedTail(28,78,70,79,154,147,155,144,160,265,258,302,320,276,333,365,325,399,362);
        pacedTail(70,56,61,101,103,188,176,208,241,269,268,294,240,346,280,384,385,340,382);
        pacedTail(0,72,91,107,120,161,174,188,215,234,269,279,327,331,282,387,373,396,377);
        lateAfterEnd();
        afterComplete();
        for(int prefix=0;prefix<=3;prefix++)for(int delay:new int[]{0,1,40,80})
        for(boolean first:new boolean[]{false,true})for(int late=15;late<=17;late++)new P25OrderTest().expiredTail(prefix,delay,first,late);
        System.out.println("PASS 96 expired P25 tails, timer or packet first");
        quickReplies();
        for(int bad:new int[]{-1,2,3,4,14})for(int delay:new int[]{45,65,89}){
            for(int lost=0;lost<=1;lost++)for(int late=lost+2;late<=7;late++)
                new P25OrderTest().openingLoss(lost,late,delay,bad);
            for(int lost=11;lost<=13;lost++)for(int late=15;late<=17;late++)
                new P25OrderTest().endAfterLoss(lost,late,delay,bad);
        }
        for(int lost=11;lost<=13;lost++){
            new P25OrderTest().endAfterLoss(lost,-1,0,-1);
            for(int late=15;late<=17;late++)new P25OrderTest().endAfterLoss(lost,late,90,-1);
        }
        System.out.println("PASS P25 312 opening and END gaps after voice loss, duplicates and independent validation");
        for(int missing=1;missing<=3;missing++)for(int delay:new int[]{64,89,90})
            for(int bad:new int[]{-1,20,21,22,32})new P25OrderTest().replyGap(missing,delay,bad);
        System.out.println("PASS P25 45 overlapping reply gaps, exact deadline, duplicates and fresh control checks");
        for(int missing=7;missing<=9;missing++)for(int delay:new int[]{45,65,89,90})
            for(int bad:new int[]{-1,2,3,4,14})new P25OrderTest().midpointGap(missing,delay,bad);
        System.out.println("PASS P25 60 paced midpoint gaps through 90 ms, loss and metadata rejection");
        for(int missing=15;missing<=17;missing++)for(int delay:new int[]{65,89,90})
            new P25OrderTest().pacedEnd(missing,delay);
        System.out.println("PASS P25 paced endings after a compressed opening and duplicate END");
        new P25OrderTest().afterEndMarker();
        for(int first=0;first<=2;first++)for(int delta:new int[]{45,65,89,90})
            for(int bad:new int[]{-1,20,21,32})for(boolean early:new boolean[]{true,false})
                new P25OrderTest().overlappingEnd(first,delta,bad,early);
        System.out.println("PASS P25 96 rapid replies, two tail gaps, bounded END and fresh controls");
        for(boolean cross:new boolean[]{false,true}){
            new P25OrderTest().overlappingLoss(cross,-1);
            new P25OrderTest().overlappingLoss(cross,cross?20:14);
        }
        System.out.println("PASS P25 independent gap expiry with lost audio and delayed metadata");
        for(boolean queued:new boolean[]{true,false})for(int first=0;first<3;first++)
            for(int bad:new int[]{-1,20,21,32})new P25OrderTest().lateEnd(queued,first,bad);
        System.out.println("PASS P25 24 delayed END cases, duplicate END, missing tail and fresh validation");
        for(int first=0;first<4;first++)for(int bad:new int[]{-1,2,3,14,20,21,32})
            delayedMarker(bad,first);
        System.out.println("PASS P25 28 early header handoffs with delayed markers and invalid blocks");
        Random changes=new Random(30592);
        for(int i=0;i<2000;i++)alternating(changes);
        System.out.println("PASS P25 2000 alternating calls with 65 ms jitter and exact attribution");
        for(int corrupt:new int[]{-1,38,39,50}){
            Random random=new Random(42);
            for(int i=0;i<1000;i++)new P25OrderTest().spacedCall(random,corrupt);
        }
        System.out.println("PASS P25 4000 spaced calls with 65 ms jitter, duplicates and rejected controls");
        for(int mask=1;mask<8;mask++)for(int delay:new int[]{46,65,89})
            for(boolean reverse:new boolean[]{false,true})new P25OrderTest().groupedEnd(mask,delay,reverse);
        System.out.println("PASS P25 42 reordered validated burst endings through 89 ms");
        new P25OrderTest().mixedTrace();
        for(int lost:new int[]{0,1,5,6,7,8})for(int late:new int[]{14,9,10,11,12,13,15,16})
            for(int spacing:new int[]{150,180,240})for(int delay:new int[]{45,65,89,90})
                for(int bad:new int[]{-1,2,3,14})new P25OrderTest().mixedLoss(lost,late,delay,spacing,bad);
        System.out.println("PASS P25 2304 mixed first-burst losses and delayed second-burst words with metadata checks");
        for(int late:new int[]{2,14,15,16})for(boolean end:new boolean[]{true,false})
            new P25OrderTest().burstDeadline(late,end);
        System.out.println("PASS P25 90 ms burst deadline, no duplicate extension, END and unverified marker loss");
        for(int late=0;late<=8;late++)for(int next:new int[]{150,160,180})
            for(int delay:new int[]{65,75,85})for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().staggered(late,next,delay,corrupt);
        System.out.println("PASS overlapping P25 delay in both bursts, ordered words and metadata validation");
        for(int late=0;late<18;late++)for(int delay:new int[]{45,55,70,89})
            for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().lateInBurst(late,corrupt,delay);
        System.out.println("PASS P25 delayed words in both bursts through 89 ms with group and algorithm validation");
        for(int delay:new int[]{321,360,380,540})for(int first=9;first<18;first++)new P25OrderTest().staleBurst(delay,false,first);
        for(int delay:new int[]{241,292,320})for(int first=9;first<18;first++)new P25OrderTest().staleBurst(delay,true,first);
        for(int delay:new int[]{241,270,292,300,303,320})for(int ahead=0;ahead<9;ahead++)
            for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().shiftedBurst(9,ahead,delay,corrupt);
        System.out.println("PASS P25 delayed second burst through 320 ms after a complete opening, all nine arrival orders");
        for(int stop=7;stop>=4;stop--)for(int first=17;first>=9;first--)
            for(int delay:new int[]{180,120,240})for(int corrupt:new int[]{-1,2,3,14})
                for(boolean end:new boolean[]{true,false})
                    new P25OrderTest().splitLoss(stop,first,delay,corrupt,end);
        System.out.println("PASS P25 864 split bursts with missing words, reordered second half, END and metadata checks");
        for(int start=1;start<=16;start++)for(int ahead=1;ahead<=8&&start+ahead<18;ahead++)
            for(int delay:new int[]{160,180,201,240})for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().shiftedBurst(start,ahead,delay,corrupt);
        System.out.println("PASS P25 shifted bursts with reordered first packets and rejected metadata");

        for(int copy=0;copy<9;copy++)for(int delay:new int[]{0,1,20,44,45,70,89})
            for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().afterBurst(copy,delay,corrupt);
        System.out.println("PASS P25 late copies after a complete opening burst preserve all words and metadata checks");
        permutations();
        for(int after=0;after<=5;after++)for(int stale=15;stale<=17;stale++)
            new P25OrderTest().rapidReturn(after,stale);
        System.out.println("PASS P25 late tail after a fresh header does not overwrite the next call");
        new P25OrderTest().incompleteKinds();
        for(int late=1;late<=16;late++)if(late%9!=8)
            for(int copy=late/9*9;copy<late;copy++)for(int corrupt:new int[]{-1,2,3,14})
                new P25OrderTest().burstCopy(late,copy,corrupt);
        System.out.println("PASS P25 duplicate burst records do not interrupt gap repair");
        for(int late=2;late<=16;late++)for(int back=2;back<=Math.min(4,late);back++)
            for(int corrupt:new int[]{-1,2,3,14})new P25OrderTest().delayedCopy(late,back,corrupt);
        System.out.println("PASS P25 delayed duplicates preserve pending speech and metadata validation");
        for(int late=0;late<18;late++)for(int delay:new int[]{0,20,44}){
            new P25OrderTest().lateInBurst(late,-1,delay);
            for(int bad:new int[]{2,3,14})new P25OrderTest().lateInBurst(late,bad,delay);
        }
        System.out.println("PASS P25 18 delayed positions in nine-frame bursts with duplicates and corrupt fields");
        for(int size:new int[]{9,6,7,8,18,1,3,4,5})for(int jitter:new int[]{0,25,55}){
            new P25OrderTest().batches(size,jitter,-1);
            for(int corrupt:new int[]{20,21,32})new P25OrderTest().batches(size,jitter,corrupt);
        }
        System.out.println("PASS P25 grouped arrivals, jitter and invalid metadata isolation");
        for(int late:new int[]{2,3,4,14,0,1,5,6,7,8,9,10,11,12,13,15}){
            new P25OrderTest().twoAhead(late,-1);
            for(int corrupt:new int[]{2,3,14})new P25OrderTest().twoAhead(late,corrupt);
        }
        System.out.println("PASS P25 two-frame reordering across all 16 in-block positions and rejected metadata");
        new P25OrderTest().duplicateTail();
        System.out.println("PASS delayed identical P25 tail neither closes nor extends the active speaker");
        for(int ms=0;ms<=45;ms++){
            new P25OrderTest().deadlines(true,ms);new P25OrderTest().deadlines(false,ms);
        }
        System.out.println("PASS P25 both boundary deadlines at 0 through 45 ms, no duplicate extension or late replay");
        new P25OrderTest().cross(false);
        new P25OrderTest().cross(true);
        System.out.println("PASS P25 final speech after next block start or end marker");
        new P25OrderTest().timeouts();
        System.out.println("PASS P25 ordered latency, missing neighbor deadline, late voice, expiry, end and disconnect");
        for(int swap=0;swap<17;swap++){
            new P25OrderTest().check(swap,-1);
            for(int k:new int[]{2,3,14})new P25OrderTest().check(swap,18+k);
        }
        System.out.println("PASS P25 all 17 adjacent swaps with duplicates, control, destination and algorithm rejection");
    }
}
