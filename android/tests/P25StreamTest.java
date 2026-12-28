package local.relay.voice;

import java.util.*;
import java.io.*;

public final class P25StreamTest implements P25Stream.Sink {
    final P25 self=new P25("N0ABC",1234567,12345),other=new P25("K1XYZ",7654321,12345);
    final P25Stream stream=new P25Stream(self,this);
    int active,ends,gaps,blocks,busy;
    long now;
    public void activity(){busy++;}
    public void audio(int source,byte[] data){
        assert source>0&&source!=self.source;
        if(data==null){
            assert active==source;
            active=0;ends++;return;
        }
        assert active==0||active==source;
        active=source;
        if(data.length==0)gaps++;else{assert data.length==11;blocks++;}
    }
    void frame(byte[] record){
        P25.Frame f=P25.parse(record,record.length);
        if(f!=null)stream.accept(f,now);
        now+=20;
    }
    void pair(P25 from,int drop,int corrupt){
        for(int i=0;i<18;i++){
            if(i==drop){now+=20;continue;}
            byte[] b=from.packet(i,new byte[11]);
            if(i==corrupt)b[1]^=1;
            frame(b);
            stream.accept(P25.parse(b,b.length),now-1);
        }
    }
    void run()throws Exception{
        pair(self,-1,-1);
        pair(new P25("K1XYZ",7654321,12346),-1,-1);
        for(int i:new int[]{2,3,4,14})pair(other,i,-1);
        pair(other,-1,14);
        pair(other,-1,2);
        assert blocks==0&&active==0&&busy>0;
        pair(other,-1,-1);
        assert blocks==18&&active==other.source;
        pair(other,7,-1);
        assert blocks==35&&gaps==1&&ends==0;
        P25 next=new P25("W1XYZ",2345678,12345);
        pair(next,-1,-1);
        assert active==next.source&&blocks==53&&ends==1;
        stream.expire(now+650);
        assert active==0&&ends==2&&!stream.active();
        now+=1000;
        pair(other,-1,-1);
        frame(P25.end());frame(P25.end());
        assert active==0&&ends==3&&blocks==71;
        List<byte[]> wire=new ArrayList<>();
        P25Sender tx=new P25Sender(other,wire::add);
        tx.begin();
        for(int i=0;i<36;i++)tx.voice(new byte[11]);
        tx.finish();tx.finish();
        assert wire.size()==37;
        for(byte[] item:wire)frame(item);
        assert ends==4&&blocks==107;
        tx.begin();tx.cancel();tx.finish();
        assert wire.size()==37;
        try{tx.voice(new byte[11]);throw new AssertionError();}catch(IOException expected){}
        System.out.println("PASS P25 stream, two callers, duplicates, silence, group and identity isolation, timeout, end and cancellation");
    }
    static void leadingLoss(){
        for(int lost=1;lost<=2;lost++){
            P25StreamTest t=new P25StreamTest();
            P25 second=new P25("W1XYZ",2345678,12345);
            for(int block=0;block<32;block++){
                // Repeatedly losing an opening record on a continuing
                // call must not drain the playback cushion by 20 ms each.
                for(int i=0;i<18;i++){
                    if(i<lost){t.now+=20;continue;}
                    t.frame(t.other.packet(i,new byte[11]));
                }
                assert t.blocks==(block+1)*(18-lost);
                assert t.gaps==block*lost:"lost "+lost+" block "+block+" gaps "+t.gaps;
                assert t.ends==0;
            }
            for(int i=lost;i<18;i++)t.frame(second.packet(i,new byte[11]));
            assert t.active==second.source&&t.ends==1&&t.gaps==31*lost;
            t.frame(P25.end());
            for(int i=lost;i<18;i++)t.frame(second.packet(i,new byte[11]));
            assert t.gaps==31*lost&&t.ends==2;
        }
        System.out.println("PASS P25 missing leading words preserve continuing call duration without padding a fresh caller");
    }
    static void pendingHandoff(){
        P25 first=new P25("K1XYZ",7654321,12345),second=new P25("W1XYZ",2345678,12345);
        // The second station starts while a missing word from the first
        // is still pending. A repeated slot can carry a new source or voice.
        for(boolean stalled:new boolean[]{false,true})
        for(int stop=2;stop<=15;stop++)for(int start:new int[]{stop,stop+2}){
            int[] played={0,0};
            P25Stream rx=new P25Stream(new P25("N0ABC",1234567,12345),new P25Stream.Sink(){
                public void activity(){}
                public void audio(int id,byte[] data){
                    if(data==null||data.length==0)return;
                    assert id==(data[0]==0?first:second).source:"wrong speaker for slot "+data[1];
                    played[data[0]]++;
                }
            });
            int time=0;
            for(int speaker=0;speaker<2;speaker++){
                for(int i=speaker==0?0:start;i<=(speaker==0?stop+2:17);i++){
                    if(speaker==0&&i==stop+1)continue;
                    byte[] word=new byte[11];word[0]=(byte)speaker;word[1]=(byte)i;
                    byte[] wire=(speaker==0?first:second).packet(i,word);
                    P25.Frame f=P25.parse(wire,wire.length);
                    rx.accept(f,time++);rx.accept(f,time++);
                }
            }
            int[] before=played.clone();
            if(!stalled)rx.expire(time+90);
            rx.expire(2000);
            if(stalled){
                assert Arrays.equals(before,played):"stale handoff emitted buffered audio";
                continue;
            }
            assert played[1]==(start==2?16:0):"unexpected second caller "+start;
        }
        System.out.println("PASS P25 28 rapid caller handoffs and 28 stalled releases during a pending gap");
    }
    static void ambiguousOpening(){
        P25 a=new P25("K1XYZ",7654321,12345),b=new P25("W1XYZ",2345678,12345);
        for(int slot=5;slot<=8;slot++)for(boolean change:new boolean[]{false,true}){
            int[] played={0,0};
            P25Stream rx=new P25Stream(new P25("N0ABC",1234567,12345),new P25Stream.Sink(){
                public void activity(){}
                public void audio(int id,byte[] data){
                    if(data==null||data.length==0)return;
                    assert id==(data[0]==1&&change?b:a).source:"ambiguous packet crossed between speakers";
                    played[data[0]]++;
                }
            });
            for(int n=0;n<2;n++){
                for(int i=-1;i<18;i++){
                    if(i==slot||n==0&&i<0)continue;
                    int index=i<0?slot:i;
                    byte[] word=new byte[11];word[0]=(byte)(i<0&&change?0:n);
                    byte[] packet=(n==1&&change?b:a).packet(index,word);
                    rx.accept(P25.parse(packet,packet.length),360L*n+180*(index/9));
                }
                rx.expire(360L*n+280);
            }
            rx.end();
            assert played[0]==17&&played[1]==(change?17:18):Arrays.toString(played);
        }
        System.out.println("PASS P25 ambiguous opening voice retained only for a confirmed continuing speaker");
    }
    static void callerMatrix(){
        ambiguousOpening();
        P25 local=new P25("N0ABC",1234567,12345);
        P25[] stations={new P25("K1XYZ",7654321,12345),new P25("W1XYZ",2345678,12345)};
        int cases=0;
        for(int spacing:new int[]{20,3})for(int stop=0;stop<18;stop++)for(int start=0;start<18;start++){
            // A jump forward with no elapsed gap, header or repeated slot
            // is indistinguishable on this wire from one continuous speaker.
            if(spacing==3&&start>stop)continue;
            cases++;
            int[] played={0,0};
            P25Stream rx=new P25Stream(local,new P25Stream.Sink(){
                public void activity(){}
                public void audio(int id,byte[] data){
                    if(data==null||data.length==0)return;
                    assert id==stations[data[0]].source:"mixed caller "+id;
                    played[data[0]]++;
                }
            });
            for(int speaker=0;speaker<2;speaker++){
                for(int i=speaker==0?0:start;i<=(speaker==0?stop:17);i++){
                    byte[] word=new byte[11];word[0]=(byte)speaker;
                    byte[] wire=stations[speaker].packet(i,word);
                    P25.Frame f=P25.parse(wire,wire.length);
                    int time=(18*speaker+i)*spacing;
                    rx.accept(f,time);rx.accept(f,time+1);
                }
            }
            rx.expire(35L*spacing+91);
            rx.expire(2000);
            assert played[0]==(stop>=14?stop+1:0)&&played[1]==(start<=2?18-start:0):
                "old stop="+stop+" new start="+start+" played="+Arrays.toString(played);
        }
        assert cases==495;
        System.out.println("PASS 324 P25 caller changes with every prefix and tail loss plus 171 compressed slot rollovers");
    }
    void lostIdentity(){
        P25 next=new P25("W1XYZ",2345678,12345);
        for(int stop=14;stop<=16;stop++){
            for(int k=0;k<=stop;k++)frame(other.packet(k,new byte[11]));
            int before=blocks;
            // Losing the old tail and the next header must not label the
            // next station's speech with the preceding station's ID.
            now+=(17-stop+5)*20;
            for(int k=5;k<18;k++)frame(next.packet(k,new byte[11]));
            assert blocks==before:"attributed "+(blocks-before)+" unverified frames to previous speaker";
            pair(next,-1,-1);
            assert blocks==before+18&&active==next.source;
            frame(P25.end());
        }
        System.out.println("PASS P25 missing tail and next header never reuse prior speaker across a block boundary");
    }
    static void jitter(int burst,int spread,int perThousand){
        P25[] stations={new P25("K1XYZ",7654321,12345),new P25("W1XYZ",2345678,12345)};
        Random rng=new Random(238);
        TreeMap<Integer,List<Integer>> wire=new TreeMap<>();
        for(int i=0;i<18000;i++){
            int at=i/burst*burst*20+rng.nextInt(spread);
            if(rng.nextInt(1000)>=perThousand)wire.computeIfAbsent(at,k->new ArrayList<>()).add(i);
        }
        class Check implements P25Stream.Sink {
            int previous=-1,words,ends;
            public void activity(){}
            public void audio(int id,byte[] voice){
                if(voice==null){ends++;return;}
                if(voice.length==0)return;
                int seq=((voice[0]&255)<<8)+(voice[1]&255);
                assert seq>previous:"replayed "+seq+" after "+previous;
                assert stations[(seq/18)%2].source==id:"wrong caller "+seq;
                previous=seq;words++;
            }
        }
        Check check=new Check();
        P25Stream rx=new P25Stream(new P25("N0ABC",1234567,12345),check);
        wire.forEach((at,seqs)->{
            for(int seq:seqs){
                byte[] voice=new byte[11];
                voice[0]=(byte)(seq>>>8);voice[1]=(byte)seq;
                byte[] packet=stations[(seq/18)%2].packet(seq,voice);
                rx.accept(P25.parse(packet,packet.length),at);
            }
        });
        rx.expire(400000);
        if(perThousand==0)assert check.words==18000&&check.ends==1000:check.words;
        else assert check.words>15000:check.words;
    }
    public static void main(String[] args)throws Exception{
        for(int loss:new int[]{0,10}){
            jitter(1,60,loss);
            jitter(9,10,loss);
            jitter(9,85,loss);
        }
        System.out.println("PASS 108000 P25 scheduled frames, interleaved delays, shuffled bursts, 1% loss, distinct speakers and ordered output");
        leadingLoss();
        pendingHandoff();
        callerMatrix();
        new P25StreamTest().lostIdentity();
        new P25StreamTest().run();
    }
}
