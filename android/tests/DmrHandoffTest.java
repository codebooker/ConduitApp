package local.relay.voice;

import java.nio.ByteBuffer;
import java.util.*;

public final class DmrHandoffTest implements Master.Listener {
    static final int A=2345678,B=3456789;
    final List<String> events=new ArrayList<>();
    public boolean listenOnly(){return true;}
    public void online(){}
    public void failed(String reason){throw new AssertionError(reason);}
    public void audio(int id,byte[] data){
        events.add((id==A?"A":id==B?"B":"?")+(data==null?"-":Integer.toString(data[0]&255)));
    }
    void expect(String expected){
        String actual=String.join(" ",events);
        if(!actual.equals(expected))throw new AssertionError(actual+" expected "+expected);
        events.clear();
    }
    byte[] frame(int from,int stream,int seq,int flags){
        byte[] p=new byte[55];
        ByteBuffer.wrap(p).put(Tgif.bytes("DMRD")).putInt(from).position(7).putInt(91).putInt(123456701)
            .put((byte)flags).putInt(stream);
        p[7]=(byte)from;p[4]=p[20]=(byte)seq;
        return p;
    }
    static byte[] speech(int marker){
        byte[] audio=new byte[27];audio[0]=(byte)marker;return audio;
    }
    private static final class Guard implements java.util.function.BooleanSupplier {
        boolean valid=true;
        public boolean getAsBoolean(){return valid;}
    }
    private Guard epoch;
    public java.util.function.BooleanSupplier radioPlaybackGuard(){
        return epoch;
    }
    void phoneCall(){
        for(Destination.Network net:Destination.Network.values()){
            for(boolean interrupted:new boolean[]{true,false}){
                epoch=new Guard();
                if(net==Destination.Network.BM){
                    Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
                    byte[] header=RewindReceiveTest.header(91,A);
                    m.voice(0x911,0,header,0);
                    m.voice(0x920,1,speech(1),10);
                    m.voice(0x920,3,speech(3),30);
                    epoch.valid=!interrupted;
                    epoch=new Guard();
                    m.expireReceive(110);
                    m.voice(0x920,4,speech(4),120);
                    m.voice(0x912,5,header,130);
                    expect(interrupted?"A1 A4 A-":"A1 A3 A4 A-");
                    continue;
                }
                for(int slot:new int[]{0,128})for(boolean header:new boolean[]{false,true}){
                    Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
                    Tgif rx=m.tgif;
                    rx.parse(frame(A,10,50,slot|1),0);
                    rx.parse(frame(B,11,1,slot|16),10);
                    epoch.valid=!interrupted;
                    epoch=new Guard();
                    if(header)rx.parse(frame(B,11,0,slot|33),60);
                    rx.parse(frame(B,11,1,slot|16),65); // late duplicate
                    rx.parse(frame(B,11,2,slot|1),70);
                    rx.advance(122);
                    rx.parse(frame(B,11,4,slot|3),130);
                    epoch.valid=!interrupted;
                    epoch=new Guard();
                    rx.advance(210);
                    rx.parse(frame(B,11,5,slot|4),220);
                    rx.parse(frame(B,11,6,slot|34),230);
                    expect(interrupted?"A50 A- B2 B5 B-":"A50 A- B1 B2 B4 B5 B-");
                }
            }
        }
        // An active guard has not retired. The listener still needs the
        // first burst to sample phone ownership after a missed hangup.
        epoch.valid=false;
        Master current=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
        current.voice(0x911,0,RewindReceiveTest.header(91,A),0);
        current.voice(0x920,1,speech(1),10);
        expect("A1");
        epoch=null;
        System.out.println("PASS interrupted DMR queues discard old voice and retain fresh bursts across owner changes");
    }
    void headerless(){
        int cases=0;
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
        for(int slot:new int[]{0,128})for(int delay=0;delay<=75;delay++)for(boolean header:new boolean[]{false,true}){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,10,2,slot|1),100);
            expect("");
            assert m.bufferedOpeningMillis(100)==75;
            rx.parse(frame(A,10,2,slot|1),100+delay/2);
            if(header)rx.parse(frame(A,10,0,slot|33),100+delay/2);
            rx.parse(frame(A,10,1,slot|16),100+delay);
            expect("A1 A2");
            assert m.bufferedOpeningMillis(100+delay)==0;
            rx.parse(frame(A,10,3,slot|34),180);
            expect("A-");
            rx.parse(frame(B,11,2,slot|1),200);
            rx.parse(frame(B,11,2,slot|1),274);
            rx.advance(274);expect("");
            rx.advance(275);expect("B2");
            rx.parse(frame(B,11,1,slot|16),276);
            rx.parse(frame(B,11,3,slot|34),280);expect("B-");
            cases++;
        }
        System.out.println("PASS "+cases+" Homebrew inverted headerless starts, late headers and missing first voice");
    }
    void rapid(){
        int cases=0,lost=0;
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM){
            for(int offset=0;offset<751;offset++)for(int mode=0;mode<6;mode++){
                Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
                Tgif rx=m.tgif;
                rx.parse(frame(A,10,50,1),0);
                boolean shortCall=mode>=4;
                int first=mode%2==0?1:2;
                for(int i:new int[]{first,3-first}){
                    byte[] p=frame(B,11,i,i==1?16:shortCall?34:1);
                    long now=offset+(i==first?0:60);
                    rx.parse(p,now);rx.parse(p,now);Arrays.fill(p,(byte)0);
                    if(i==first&&mode/2==1)rx.parse(frame(B,11,0,33),now+10);
                }
                rx.advance(220);
                if(!shortCall)rx.parse(frame(B,11,3,34),230);
                cases++;
                if(!String.join(" ",events).equals(shortCall?"A50 A- B1 B-":"A50 A- B1 B2 B-"))lost++;
                events.clear();
            }
        }
        if(lost!=0)throw new AssertionError(lost+" incomplete of "+cases);
        System.out.println("PASS "+cases+" Homebrew replies across missing boundaries, delayed headers and reversed openings");
    }
    void overlappingTail(){
        int cases=0;
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
        for(int slot:new int[]{0,128})for(int from:new int[]{A,B})for(int base:new int[]{50,254,255})
        for(boolean reversed:new boolean[]{false,true})for(boolean brief:new boolean[]{false,true})
        for(int endAt:new int[]{10,110})for(int arrival:new int[]{30,74,75,76,-1}){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,10,base,slot|1),0);
            rx.parse(frame(A,10,base+2,slot|34),endAt);
            byte[] first=frame(from,11,1,slot|16);
            byte[] second=frame(from,11,2,slot|(brief?34:1));
            rx.parse(reversed?second:first,endAt+5);
            if(arrival<0||arrival>=60)rx.parse(reversed?first:second,endAt+60);
            // This fills a hole before the known end, even when the reader
            // gets the datagram just as the 75 ms reorder deadline expires.
            if(arrival<0){
                rx.advance(endAt+74);
                assert events.size()==1:"lost the existing final burst wait";
                rx.advance(endAt+75);
                assert events.size()>=3:"late end delayed the next caller";
            }else rx.parse(frame(A,10,base+1,slot|2),endAt+arrival);
            if(arrival>=0&&arrival<60)rx.parse(reversed?first:second,endAt+60);
            rx.advance(endAt+80);
            if(!brief)rx.parse(frame(from,11,3,slot|34),endAt+85);
            rx.parse(frame(A,10,base+1,slot|2),endAt+90);
            rx.advance(endAt+190);
            String who=from==A?"A":"B";
            expect("A"+base+(arrival<0?"":" A"+((base+1)&255))+" A- "+who+"1 "+(brief?"":who+"2 ")+who+"-");
            cases++;
        }
        System.out.println("PASS "+cases+" Homebrew replies overlapping reordered final speech, stream changes and sequence wrap");
    }
    void crossedOpening(){
        int count=0;
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
        for(int slot:new int[]{0,128})for(int from:new int[]{A,B})
        for(int first:new int[]{1,2})for(int endAt=1;endAt<=3;endAt++)
        for(boolean header:new boolean[]{false,true})for(boolean shortCall:new boolean[]{true,false}){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,10,50,slot|1),0);
            int step=0;
            for(int seq:new int[]{first,3,3-first}){
                long time=10+step*15;
                byte[] packet=frame(from,11,seq,slot|(seq==1?16:seq==3&&shortCall?34:seq-1));
                rx.parse(packet,time);rx.parse(packet,time+1);Arrays.fill(packet,(byte)0);
                if(++step==endAt){
                    rx.parse(frame(A,10,51,slot|34),time+2);
                    rx.parse(frame(A,10,51,slot|34),time+3);
                }
                if(header&&step==2)rx.parse(frame(from,11,0,slot|33),time+4);
            }
            if(!shortCall)rx.parse(frame(from,11,4,slot|34),60);
            rx.advance(220);
            String who=from==A?"A":"B";
            expect("A50 A- "+who+"1 "+who+"2 "+(shortCall?"":who+"3 ")+who+"-");
            if(m.occupiedUntil>Master.now()+Master.TURNAROUND_MS)
                throw new AssertionError("completed reply still busy");
            count++;
        }
        System.out.println("PASS "+count+" Homebrew overlapping ends, reversed replies, repeated packets and late headers");
    }
    void missingOpening(){
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
        for(int slot:new int[]{0,128})for(int first=1;first<=2;first++)for(int mode=0;mode<5;mode++){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,10,50,slot|1),0);
            rx.parse(frame(B,11,first,slot|(first==1?16:1)),first==1?10:70);
            rx.parse(frame(B,11,3,slot|2),130);
            rx.advance(160);
            rx.parse(frame(B,11,3,slot|2),175);
            expect("A50");
            if(mode==4)rx.parse(frame(A,10,51,slot|2),180);
            rx.parse(frame(B,mode==3?12:11,4,slot|(mode==1?34:3)),mode==2?210:190);
            rx.advance(290);
            if(mode>=2){expect(mode==4?"A51":"");continue;}
            if(mode==0)rx.parse(frame(B,11,5,slot|34),300);
            expect("A- B"+first+" B3 "+(mode==0?"B4 ":"")+"B-");
        }
        System.out.println("PASS Homebrew missing terminator, header and one opening voice burst");
    }
    void crossedLoss(){
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,20,50,1),0);
            rx.parse(frame(B,21,1,16),10);
            rx.parse(frame(B,21,2,34),25);
            rx.parse(frame(B,21,0,33),35);
            expect("A50 A- B1 B-");
            if(m.occupiedUntil>Master.now()+Master.TURNAROUND_MS)
                throw new AssertionError("late header reopened a completed call");
            for(int first=1;first<=2;first++){
                long start=first*200;
                rx.parse(frame(A,30+first,50,1),start);
                rx.parse(frame(B,40+first,first,first==1?16:1),start+10);
                rx.parse(frame(A,30+first,51,34),start+20);
                rx.parse(frame(B,40+first,3,2),start+30);
                rx.parse(frame(B,40+first,4,34),start+50);
                rx.advance(start+104);expect(first==1?"A50 A- B1":"A50 A-");
                rx.advance(start+105);expect(first==1?"B3 B-":"B2 B3 B-");
                rx.parse(frame(B,40+first,2,1),start+110);expect("");
            }
            rx.parse(frame(A,60,50,1),600);
            rx.parse(frame(B,61,1,16),610);
            rx.parse(frame(B,61,3,2),630);
            rx.advance(1351);expect("A50 A-");
        }
        System.out.println("PASS Homebrew crossed replies with lost bursts, late headers and expired candidates");
    }
    void isolation(){
        for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
        for(int mode=0;mode<=12;mode++){
            Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            Tgif rx=m.tgif;
            rx.parse(frame(A,10,50,1),0);
            rx.parse(frame(B,11,1,16),10);
            byte[] p=frame(B,11,2,1);
            switch(mode){
                case 0:p=frame(B,12,2,1);break;
                case 1:p=frame(A,11,2,1);break;
                case 2:p[15]|=128;break;
                case 3:p[15]|=64;break;
                case 4:p[10]=92;break;
                case 5:p[15]=3;break;
                case 6:p=frame(B,11,1,16);break;
                case 7:rx.parse(frame(B,11,1,16),130);break;
                case 8:rx.parse(frame(A,10,51,2),32);break;
                case 9:rx.parse(frame(A,10,51,34),32);break;
            }
            rx.parse(p,mode==7?145:70);
            if(mode==10)rx.parse(frame(A,10,51,2),119);
            if(mode==11)m.disconnect();
            if(mode==12){
                rx.parse(frame(B,11,4,34),75);
                rx.parse(frame(B,11,3,2),80);
                rx.advance(119);expect("A50");
                rx.advance(120);expect("A- B1 B2 B3 B-");
                continue;
            }
            rx.advance(220);
            expect(mode==9?"A50 A- B1 B2":mode==8||mode==10?"A50 A51":"A50");
        }
        System.out.println("PASS Homebrew slot, stream, source, group, private, duplicate, expiry, resumption, disconnect and delayed end isolation");
    }
    void deadlines(){
        for(int mask:new int[]{-1,255}){
            DmrOrder order=new DmrOrder(mask,(data,time)->audio(A,data));
            order.start(mask-1);
            order.offer((mask+1)&mask,speech(2),0);
            order.offer((mask+3)&mask,speech(4),60);
            order.expire(74);expect("");
            order.expire(75);expect("A2");
            assert order.due()==135;
            order.offer((mask+2)&mask,speech(3),134);expect("A3 A4");
            assert !order.pending();
        }
        System.out.println("PASS DMR independent gap deadlines across both counter wraps");
    }
    void overlap(){
        int count=0;
        for(Destination.Network net:Destination.Network.values()){
            boolean bm=net==Destination.Network.BM;
            Master m=new Master("N0ABC",bm?1234567:123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            byte[] h=RewindReceiveTest.header(91,A);
            for(int base:new int[]{0,253,254,255,Integer.MAX_VALUE-1,-2}){
                for(int i=1;i<=4;i++)for(int j=1;j<=4;j++)for(int k=1;k<=4;k++){
                    if(i==j||i==k||j==k)continue;
                    int sid=++count;
                    long at=sid*2000L;
                    if(bm)m.voice(0x911,base,h,at);
                    else m.tgif.parse(frame(A,sid,base,33),at);
                    String expected="";
                    for(int n=1;n<=3;n++)expected+="A"+((base+n)&255)+" ";
                    for(int n:new int[]{i,j,k,10-i-j-k}){
                        for(int dup=0;dup<2;dup++){
                            at+=8;
                            if(bm)m.voice(n==4?0x912:0x920,base+n,n==4?h:speech(base+n),at);
                            else m.tgif.parse(frame(A,sid,base+n,n==4?34:n==1?16:n),at);
                        }
                    }
                    expect(expected+"A-");
                }
            }
        }
        assert count==720;
        System.out.println("PASS 720 DMR voice and end permutations with duplicates and wrap on all five networks");
    }
    void rewindPairs(){
        Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
        byte[] header=RewindReceiveTest.header(91,A);
        for(int base:new int[]{0,1,-3,-2,-1,Integer.MAX_VALUE-2,Integer.MAX_VALUE-1,Integer.MAX_VALUE,Integer.MIN_VALUE}){
            m.voice(0x911,base,header);
            byte[] second=speech(2);
            m.voice(0x920,base+2,second);Arrays.fill(second,(byte)0);
            m.voice(0x920,base+2,speech(99));
            m.voice(0x920,base+1,speech(1));
            m.voice(0x920,base+4,speech(4));
            m.voice(0x920,base+3,speech(3));
            m.voice(0x912,base+6,header);
            m.voice(0x912,base+6,header);
            m.voice(0x920,base+5,speech(5));
            expect("A1 A2 A3 A4 A5 A-");
        }
        System.out.println("PASS BrandMeister opening, middle and final adjacent swaps, duplicate voice and end, signed and unsigned wrap");
    }
    void crossedCalls(){
        int cases=0;
        byte[] a=RewindReceiveTest.header(91,A),b=RewindReceiveTest.header(91,B);
        for(int base:new int[]{0,1234,-3,-2,Integer.MAX_VALUE-2,Integer.MAX_VALUE})
            for(boolean ended:new boolean[]{false,true})for(int late=0;late<4;late++){
                Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
                m.voice(0x911,base,a,0);
                m.voice(0x920,base+1,speech(1),10);
                if(ended)m.voice(0x912,base+2,a,20);
                m.voice(0x911,base+3,b,30);
                expect("A1 A-");
                m.voice(0x911,base+3,b,31); // duplicate header must preserve the guard
                if(late==0)m.voice(0x920,base+1,speech(1),31);
                if(late==1)m.voice(0x911,base,a,31);
                if(late==2)m.voice(0x912,base+2,new byte[0],31);
                m.voice(0x920,base+4,speech(4),40);
                if(late==3)m.voice(0x912,base+2,new byte[0],41);
                m.voice(0x920,base+5,speech(5),50);
                m.voice(0x912,base+6,b,60);
                expect("B4 B5 B-");
                // After B ends, A may legitimately reset both counters.
                m.voice(0x911,base,a,70);m.voice(0x920,base+1,speech(7),80);
                m.voice(0x912,base+2,new byte[0],90);expect("A7 A-");
                cases++;
            }
        // A peer can restart voice numbering separately, well behind
        // the active reorder window, even if the headers are consecutive.
        Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
        m.voice(0x911,0,a,0);
        m.voice(0x920,90,speech(90),5500);
        m.voice(0x912,91,a,5510);
        m.voice(0x911,92,b,5520);
        m.voice(0x911,0,a,5521);
        m.voice(0x920,1,speech(1),5530);
        m.voice(0x912,2,new byte[0],5540);
        expect("A90 A- B1 B-");
        System.out.println("PASS "+cases+" Rewind rapid caller transitions with delayed speech, header or anonymous end");
    }
    void dueIsolation(){
        for(Destination.Network net:Destination.Network.values()){
            if(net==Destination.Network.BM){
                for(boolean expired:new boolean[]{false,true}){
                    Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
                    byte[] header=RewindReceiveTest.header(91,A);
                    m.voice(0x911,0,header,0);
                    m.receiveSpeech(1,speech(1),10);
                    m.voice(0x912,3,header,20);
                    if(!expired)m.receiveSpeech(2,new byte[26],95);
                    m.receiveSpeech(2,speech(2),expired?10+Destination.BM_IDLE_MS:96);
                    expect("A1 A-");
                }
                continue;
            }
            for(int kind=0;kind<6;kind++){
                Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
                Tgif rx=m.tgif;
                rx.parse(frame(A,71,1,16),10);
                rx.parse(frame(A,71,3,34),20);
                byte[] late=frame(kind==0?B:A,kind==1?72:71,2,kind==2?129:kind==3?65:1);
                if(kind==4)late[10]=92;
                rx.parse(late,kind==5?10+Tgif.IDLE_MS:95);
                // A valid new stream may begin only after the old end.
                expect("A1 A-");
                if(kind<=2){
                    rx.advance(169);expect("");
                    rx.advance(170);expect(kind==0?"B2":"A2");
                }
            }
        }
        System.out.println("PASS expired DMR calls, malformed Rewind, foreign stations, streams, slots, private and group isolation");
    }
    void dueSpeech(){
        int count=0;
        for(Destination.Network net:Destination.Network.values())
        for(int base:new int[]{1,255,-1,Integer.MAX_VALUE})
        for(int delay:new int[]{74,75,76,110})
        for(boolean end:new boolean[]{false,true}){
            boolean bm=net==Destination.Network.BM;
            Master m=new Master("N0ABC",bm?1234567:123456701,"127.0.0.1",62031,
                bm?91:net.group(91),new byte[]{0},this);
            if(bm){
                byte[] header=RewindReceiveTest.header(91,A);
                m.voice(0x911,base-1,header,1);
                m.voice(0x920,base,speech(base),2);
                m.voice(end?0x912:0x920,base+2,end?header:speech(base+2),10);
                m.receiveSpeech(base+1,speech(base+1),10+delay);
                if(!end)m.voice(0x912,base+3,header,130);
            }else{
                Tgif rx=m.tgif;
                rx.parse(frame(A,71,base,16),2);
                rx.parse(frame(A,71,base+2,end?34:2),10);
                rx.parse(frame(A,71,base+1,1),10+delay);
                if(!end)rx.parse(frame(A,71,base+3,34),130);
            }
            expect("A"+(base&255)+" A"+((base+1)&255)+(end?"":" A"+((base+2)&255))+" A-");
            count++;
        }
        System.out.println("PASS "+count+" DMR speech arrivals racing an unprocessed reorder deadline, queued ends and wrap");
    }
    void rewindTimers(){
        for(int gap=1000;gap<=1301;gap++){
            Master stream=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
            stream.voice(0x911,0,RewindReceiveTest.header(91,A),0);
            stream.voice(0x920,1,speech(1),10);
            stream.expireReceive(10+gap);
            stream.voice(0x920,2,speech(2),10+gap);
            expect(gap<=1300?"A1 A2":"A1 A-");
        }
        System.out.println("PASS 302 BrandMeister gaps at the handoff boundary");
        Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
        byte[] a=RewindReceiveTest.header(91,A),b=RewindReceiveTest.header(91,B);
        m.voice(0x911,0,a,0);
        m.voice(0x920,2,speech(2),10);m.voice(0x920,2,speech(9),84);expect("");
        m.expireReceive(85);expect("A2");
        m.voice(0x920,1,speech(1),86);
        m.voice(0x912,4,a,90);m.voice(0x912,4,a,164);expect("");
        m.expireReceive(165);m.voice(0x920,3,speech(3),166);expect("A-");
        m.voice(0x911,5,a,200);m.voice(0x920,6,speech(6),201);
        m.voice(0x912,8,a,202);m.voice(0x911,9,a,203);
        m.voice(0x920,10,speech(10),204);m.voice(0x912,11,a,205);
        expect("A6 A- A10 A-");
        m.voice(0x911,12,a,300);m.voice(0x920,14,speech(14),305);
        m.voice(0x911,15,b,310);m.voice(0x920,16,speech(16),320);
        m.expireReceive(400);expect("B16");
        m.voice(0x920,18,speech(18),410);assert m.tune(3100);
        m.expireReceive(500);expect("");
        Master d=new Master("N0ABC",1234567,"127.0.0.1",0,Destination.PRIVATE+A,new byte[]{1},this);
        a[0]=3;a[3]=(byte)(d.id>>16);a[4]=(byte)(d.id>>8);a[5]=(byte)d.id;
        d.voice(0x911,0,a,0);d.voice(0x912,2,a,10);d.voice(0x920,1,speech(1),84);
        expect("A1 A-");
        d.voice(0x911,3,a,100);d.voice(0x920,5,speech(5),110);
        d.disconnect();d.expireReceive(200);expect("");
        System.out.println("PASS Rewind 75 ms boundary, duplicate end, rapid rekey, caller change, private call, retune and disconnect");
    }
    void homebrewEnds(Destination.Network network){
        Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,network.group(91),new byte[]{0},this);
        for(int base=0;base<256;base++){
            int sid=base+1800;
            Tgif rx=m.tgif;
            rx.parse(frame(A,sid,base,16),2000);
            rx.parse(frame(A,sid,base+2,34),2020);
            rx.parse(frame(A,sid,base+2,34),2093);
            rx.parse(frame(A,sid,base+1,1),2094);
            expect("A"+base+" A"+((base+1)&255)+" A-");
        }
        Tgif rx=m.tgif;
        rx.parse(frame(A,2201,0,33),2300);
        rx.parse(frame(A,2201,2,34),2305);
        rx.parse(frame(A,2201,1,16),2310);
        expect("A1 A-");
        rx.parse(frame(A,2202,5,16),2400);
        rx.parse(frame(A,2202,7,34),2405);
        rx.parse(frame(A,2202,7,34),2479);expect("A5");
        rx.advance(2480);expect("A-");
        rx.parse(frame(A,2202,6,1),2481);expect("");
    }
    // Each bit swaps one adjacent pair. Reject overlapping pairs and send
    // every packet twice, including the terminator. Start near wrap.
    void patterns(){
        int count=0;
        byte[] header=RewindReceiveTest.header(91,A);
        for(Destination.Network network:Destination.Network.values()){
            boolean rewind=network==Destination.Network.BM;
            Master m=new Master("N0ABC",rewind?1234567:123456701,"127.0.0.1",62031,network.group(91),new byte[]{0},this);
            for(int bits=0;bits<(1<<15);bits++){
                if((bits&(bits<<1))!=0)continue;
                int stream=10000+bits;
                long time=count*1000L;
                if(rewind)m.voice(0x911,-8,header,time);
                else m.tgif.parse(frame(A,stream,248,33),time);
                for(int k=0;k<16;k++){
                    int pos=k+1+((bits>>k)&1)-(((bits<<1)>>k)&1);
                    for(int dup=0;dup<2;dup++){
                        long at=time+10+20*k+dup;
                        if(rewind)m.voice(pos==16?0x912:0x920,pos-8,pos==16?header:speech((248+pos)&255),at);
                        else m.tgif.parse(frame(A,stream,248+pos,pos==16?34:pos==1?16:pos%6),at);
                    }
                }
                expect("A249 A250 A251 A252 A253 A254 A255 A0 A1 A2 A3 A4 A5 A6 A7 A-");
                count++;
            }
        }
        assert count==7985:count;
        System.out.println("PASS 7985 DMR calls across five networks, every disjoint swap in 16 packets with duplicates and wrap");
    }
    void rewind(){
        Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
        byte[] a=RewindReceiveTest.header(91,A),b=RewindReceiveTest.header(91,B),audio=new byte[27];
        m.voice(0x911,0,a);m.voice(0x920,1,audio);
        m.voice(0x911,3,b);m.voice(0x920,4,audio);
        m.voice(0x912,2,a);
        m.voice(0x912,5,RewindReceiveTest.header(92,B));
        m.voice(0x920,6,audio);m.voice(0x912,7,b);
        m.expireReceive(Master.now()+Master.BURST_WAIT);
        expect("A0 A- B0 B0 B-");
        m.voice(0x911,8,b);m.voice(0x920,9,audio);m.voice(0x912,10,new byte[0]);
        expect("B0 B-");
    }
    void direct(){
        Master m=new Master("N0ABC",1234567,"127.0.0.1",0,Destination.PRIVATE+A,new byte[]{1},this);
        byte[] a=RewindReceiveTest.header(0,A),audio=new byte[27];
        a[0]=3;a[3]=(byte)(m.id>>16);a[4]=(byte)(m.id>>8);a[5]=(byte)m.id;
        m.voice(0x911,1,a);m.voice(0x920,2,audio);
        for(int field:new int[]{0,4,8}){
            byte[] bad=a.clone();bad[field]^=1;m.voice(0x912,3,bad);
        }
        m.voice(0x912,4,new byte[8]);m.voice(0x920,5,audio);m.voice(0x912,6,a);
        m.expireReceive(Master.now()+Master.BURST_WAIT);
        expect("A0 A0 A-");
    }
    void swap(Destination.Network network){
        Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,network.group(91),new byte[]{0},this);
        Tgif rx=m.tgif;
        for(int base=0;base<256;base++){
            int stream=base+900;
            int first=(base+1)&255,second=(base+2)&255;
            rx.parse(frame(A,stream,base,33),1000);
            rx.parse(frame(A,stream,second,1),1010);
            rx.parse(frame(A,stream,second,1),1030);
            rx.parse(frame(A,stream,base,4),1040); // stale burst at header index
            expect("");
            rx.parse(frame(A,stream,first,16),1084);
            rx.parse(frame(A,stream,first,16),1085);
            rx.parse(frame(A,stream,base+3,34),1090);
            expect("A"+first+" A"+second+" A-");
        }
    }
    void homebrew(Destination.Network network){
        Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,network.group(91),new byte[]{0},this);
        Tgif rx=m.tgif;
        rx.parse(frame(A,100,253,16));
        rx.parse(frame(B,200,0,161)); // different slot
        rx.parse(frame(B,200,1,16)); // no matching header
        rx.parse(frame(A,100,254,1));
        rx.parse(frame(B,200,0,33)); // lost terminator, next caller
        rx.parse(frame(A,100,0,33)); // delayed previous header
        rx.parse(frame(A,100,255,2));
        rx.parse(frame(B,200,1,16));
        rx.parse(frame(A,100,0,34));
        rx.parse(frame(B,200,2,34));
        expect("A253 A254 A- B1 B-");
        rx.parse(frame(B,300,254,16));
        byte[] early=frame(B,300,0,2);
        rx.parse(early);Arrays.fill(early,(byte)0);
        rx.parse(frame(B,300,0,2));
        rx.parse(frame(B,300,255,1));rx.parse(frame(B,300,1,34));
        expect("B254 B255 B0 B-");
        rx.parse(frame(A,400,1,16));rx.parse(frame(A,400,3,2));
        rx.parse(frame(A,400,4,34));
        rx.advance(Master.now()+Master.BURST_WAIT);
        expect("A1 A3 A-");
        rx.parse(frame(A,500,1,16));rx.parse(frame(A,500,3,2));
        rx.parse(frame(A,501,0,33));rx.parse(frame(A,501,1,16));rx.parse(frame(A,501,2,34));
        expect("A1 A3 A- A1 A-");
    }
    void timing(Destination.Network network){
        Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,network.group(91),new byte[]{0},this);
        Tgif rx=m.tgif;
        rx.parse(frame(A,600,1,16),100);
        rx.parse(frame(A,600,3,2),220);
        rx.parse(frame(B,700,2,1),250); // unrelated, cannot release pending
        rx.advance(294);expect("A1");
        rx.advance(295);expect("A3");
        rx.parse(frame(A,600,2,1),296); // too late
        rx.advance(970);expect("");
        rx.advance(971);expect("A-");
        rx.parse(frame(B,700,0,33),980);
        rx.parse(frame(B,700,1,34),985);
        rx.advance(1800);expect(""); // header without voice
        rx.parse(frame(B,800,1,16),1900);rx.parse(frame(B,800,3,2),2020);
        m.disconnect();rx.advance(3000);expect("B1");
    }
    // Real UDP loopback. No external account or connection.
    final class Loopback extends TgifTest {
        public void audio(int id,byte[] data){results.add(id+":"+(data==null?"end":Integer.toString(data[0]&255)));}
        void verify(Destination.Network network)throws Exception{
            try(var s=new java.net.DatagramSocket(0,java.net.InetAddress.getByName("127.0.0.1"))){
                socket=s;s.setSoTimeout(2200);
                Master m=new Master("N0ABC",id,"127.0.0.1",s.getLocalPort(),network.group(91),new byte[]{1},this);
                try{
                    m.start();read("RPTL",8);ack(456);read("RPTK",40);
                    ack(id);read("RPTC",302);ack(id);confirmLogin();expect("online");
                    send(packet(A,6,50,1));expect(A+":50");
                    send(packet(B,7,2,34));send(packet(B,7,1,16));
                    // No packet follows. The selector must wake before idle disconnect.
                    if(!(A+":end").equals(results.poll(550,java.util.concurrent.TimeUnit.MILLISECONDS)))
                        throw new AssertionError("missing reply timer");
                    expect(B+":1");expect(B+":end");
                    send(packet(A,70,50,1));expect(A+":50");
                    send(packet(B,71,2,1));send(packet(A,70,51,34));
                    send(packet(B,71,3,2));send(packet(B,71,1,16));send(packet(B,71,4,34));
                    expect(A+":end");expect(B+":1");expect(B+":2");expect(B+":3");expect(B+":end");
                    send(packet(A,9,0,33));
                    for(int seq:new int[]{4,3,2,1})send(packet(A,9,seq,seq==4?34:seq==1?16:seq));
                    expect(A+":1");expect(A+":2");expect(A+":3");expect(A+":end");
                    send(packet(A,10,1,16));expect(A+":1");
                    send(packet(A,10,3,2));send(packet(A,10,2,1));
                    expect(A+":2");expect(A+":3");
                    send(packet(B,20,0,33));send(packet(B,20,1,16));
                    expect(A+":end");expect(B+":1");
                    send(packet(A,10,4,34));send(packet(B,20,3,2));
                    // Without another packet the selector must wake for the gap.
                    if(!(B+":3").equals(results.poll(550,java.util.concurrent.TimeUnit.MILLISECONDS)))
                        throw new AssertionError("gap timer");
                    send(packet(B,20,5,4));
                    assert m.tune(network.group(3100));
                    expect(B+":end");expect("online");
                    assert results.poll(130,java.util.concurrent.TimeUnit.MILLISECONDS)==null;
                    m.disconnect();read("RPTCL",9);
                }finally{m.disconnect();m.join(1200);}
                assert !m.isAlive()&&results.isEmpty();
            }
        }
        byte[] packet(int from,int stream,int seq,int flags){return DmrHandoffTest.this.frame(from,stream,seq,flags);}
    }
    void pendingHeader(){
        for(Destination.Network net:Destination.Network.values())for(int mode=0;mode<3;mode++){
            boolean bm=net==Destination.Network.BM;
            Master m=new Master("N0ABC",bm?1234567:123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
            int limit=bm?Destination.BM_IDLE_MS:Tgif.IDLE_MS;
            int[] ended={0};
            m.openingEnded=()->ended[0]++;
            byte[] wrong=frame(A,10,0,33);wrong[10]=92;
            if(bm)m.voice(0x911,0,RewindReceiveTest.header(92,A),0);
            else m.tgif.parse(wrong,0);
            assert m.bufferedOpeningMillis(0)==0;
            for(long time:new long[]{100,200,300}){
                if(bm)m.voice(0x911,0,RewindReceiveTest.header(91,A),time);
                else m.tgif.parse(frame(A,10,0,33),time);
                assert m.bufferedOpeningMillis(time)==100+limit-time;
            }
            expect("");
            if(mode==0){
                assert m.bufferedOpeningMillis(100+limit)==0;
            }else if(mode==1){
                if(bm)m.voice(0x912,1,new byte[0],310);
                else m.tgif.parse(frame(A,10,1,34),310);
                assert m.bufferedOpeningMillis(310)==0;
                expect("");
            }else{
                if(bm)m.voice(0x920,1,speech(1),310);
                else m.tgif.parse(frame(A,10,1,16),310);
                assert m.bufferedOpeningMillis(310)==0;
                expect("A1");
            }
            assert ended[0]==(mode==1?1:0);
        }
        System.out.println("PASS DMR header grace rejects wrong groups, ignores duplicate headers, ends on voice, terminator or expiry");
    }
    private long elapsed;
    public long elapsedTimeMs(){return elapsed==0?Master.now():elapsed;}
    void sleepBetweenCallers(){
        for(Destination.Network net:Destination.Network.values()){
            boolean bm=net==Destination.Network.BM;
            elapsed=Master.now()+900000;
            Master m=new Master("N0ABC",bm?1234567:123456701,"127.0.0.1",62031,net.group(91),new byte[]{1},this);
            int idle=bm?Destination.BM_IDLE_MS:Tgif.IDLE_MS;
            if(bm)m.voice(0x911,0,RewindReceiveTest.header(91,A));
            else m.tgif.parse(frame(A,10,0,33));
            assert m.bufferedOpeningMillis()==idle&&m.occupied():net;
            elapsed+=idle-1;
            assert m.bufferedOpeningMillis()==1:net+" opening froze";
            if(bm)m.voice(0x920,1,speech(1));else m.tgif.parse(frame(A,10,1,16));
            expect("A1");
            // Queue a future burst behind a missing packet before sleep.
            if(bm)m.voice(0x920,3,speech(3));else m.tgif.parse(frame(A,10,3,2));
            expect("");
            Master.DmrDial dial=m.new DmrDial(){long time(){return 4000;}};
            assert dial.mediaWake(elapsed+75)==4075;
            assert dial.mediaWake(Long.MAX_VALUE)==Long.MAX_VALUE;
            elapsed+=1600;
            assert dial.mediaWake(elapsed-1)==4000;
            assert !m.occupied():net+" stale busy";
            // A lost END followed by an old burst must not revive the caller.
            if(bm)m.receiveSpeech(2,speech(2),elapsed);else m.tgif.parse(frame(A,10,2,1));
            expect("A-");
            if(bm){
                m.voice(0x911,3,RewindReceiveTest.header(91,B));
                m.voice(0x920,4,speech(4));
            }else m.tgif.parse(frame(B,11,4,3));
            expect("B4");
            assert m.occupied():net+" fresh caller";
        }
        elapsed=0;
        System.out.println("PASS five DMR networks, elapsed opening, lost end across sleep, stale speech and next caller");
    }
    public static void main(String[] args)throws Exception{
        var t=new DmrHandoffTest();t.sleepBetweenCallers();t.dueSpeech();t.dueIsolation();t.pendingHeader();
        t.overlappingTail();t.phoneCall();t.headerless();t.rapid();t.crossedOpening();t.crossedLoss();t.missingOpening();t.isolation();t.crossedCalls();t.deadlines();t.overlap();t.rewind();t.direct();
        t.rewindPairs();t.rewindTimers();t.patterns();
        for(Destination.Network n:Destination.Network.values())if(n!=Destination.Network.BM)t.homebrewEnds(n);
        System.out.println("PASS four Homebrew networks, 1024 reversed final bursts, single-burst calls, late and missing last audio");
        int count=0;
        for(Destination.Network n:Destination.Network.values())if(n!=Destination.Network.BM){t.homebrew(n);t.timing(n);t.swap(n);t.new Loopback().verify(n);count++;}
        assert count==4;
        System.out.println("PASS 1024 swapped first burst pairs with duplicates, every sequence offset, private call end validation");
        System.out.println("PASS TGIF, FreeDMR, System X and ADN UDP loopback, gap deadline and retune with pending voice");
        System.out.println("PASS DMR delayed terminator isolation, four Homebrew networks, missing end, adjacent reorder and wrap");
    }
}
