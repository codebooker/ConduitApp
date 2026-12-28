package local.relay.voice;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public final class ReflectorOrderTest implements M17Receiver.Sink,YsfReceiver.Sink {
    final M17 m=new M17("N0ABC",'D',"M17-M17",'C'),other=new M17("K1XYZ",'D',"M17-M17",'C');
    final Ysf y=new Ysf("N0ABC"),remote=new Ysf("K1XYZ");
    final BlockingQueue<String> events=new LinkedBlockingQueue<>();
    volatile boolean active=true;
    public void linked(){}
    public void heartbeat(){}
    int activityCount;
    public void activity(){activityCount++;}
    public void offline(){}
    public boolean running(){return active;}
    public void end(){events.add("end");}
    public void frame(M17.Frame f,int gap){events.add(f.sequence+"/"+gap);}
    public void voice(Ysf.Frame f,int gap){events.add(f.sequence+"/"+gap);}
    void expect(String text)throws Exception{
        String got=events.poll(1,TimeUnit.SECONDS);
        if(!text.equals(got))throw new AssertionError("expected "+text+" got "+got);
    }
    byte[] packet(boolean fusion,int seq,boolean end){
        return fusion?remote.packet(end?Ysf.END:Ysf.VOICE,seq+128,end?null:new byte[245]):
            other.voice(8,seq,end,true,new byte[16]);
    }
    void socket(boolean fusion)throws Exception{
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket server=new DatagramSocket(0,host);
            SessionSocket client=new SessionSocket(host,server.getLocalPort())){
            FutureTask<Void> task=new FutureTask<>(()->{
                if(fusion)new YsfReceiver(y,this).run(client);
                else new M17Receiver(m,this).run(client);
                return null;
            });
            Thread thread=new Thread(task);thread.setDaemon(true);thread.start();
            DatagramPacket p=new DatagramPacket(new byte[64],64);
            server.setSoTimeout(2000);server.receive(p);
            server.connect(p.getSocketAddress());
            byte[] ack=fusion?remote.poll():new byte[]{65,67,75,78};
            server.send(new DatagramPacket(ack,ack.length));
            int mask=fusion?127:32767;
            for(int n:new int[]{mask-1,0,0,mask,2,2}){
                byte[] b=packet(fusion,n,false);server.send(new DatagramPacket(b,b.length));
            }
            expect((mask-1)+"/0");expect(mask+"/0");expect("0/0");expect("2/1");
            for(int n:new int[]{1,4,4,3,3}){
                byte[] b=packet(fusion,n,n==4);server.send(new DatagramPacket(b,b.length));
            }
            expect("3/0");if(!fusion)expect("4/0");expect("end");
            if(fusion){
                byte[] header=remote.packet(Ysf.HEADER,0,null);
                M17Test.send(server,header);M17Test.send(server,packet(true,30,false));
                expect("30/0");
                Thread.sleep(140);
                M17Test.send(server,header);
                Thread.sleep(100);
                for(int n:new int[]{2,1,3})M17Test.send(server,packet(true,n,n==3));
                expect("end");expect("1/0");expect("2/0");expect("end");
                System.out.println("PASS Fusion UDP rapid same-station restart after lost end with inverted speech");
            }else{
                M17 second=new M17("W2XYZ",'D',"M17-M17",'C');
                byte[] initial=other.voice(9,9,false,true,new byte[16]);
                server.send(new DatagramPacket(initial,initial.length));expect("9/0");
                for(int n:new int[]{1,0,1,2}){
                    byte[] b=second.voice(9,n,n==2,true,new byte[16]);
                    server.send(new DatagramPacket(b,b.length));
                }
                expect("end");expect("0/0");expect("1/0");expect("2/0");expect("end");
                for(boolean high:new boolean[]{false,true}){
                    int stream=high?11:10;
                    M17Test.send(server,other.voice(stream,14,false,high,new byte[high?16:8]));
                    expect("14/0");
                    for(int seq:new int[]{1,3,1,2})M17Test.send(server,second.voice(stream,seq,seq==3,high,new byte[high?16:8]));
                    expect("end");expect("1/0");expect("2/0");expect("3/0");expect("end");
                }
                for(boolean high:new boolean[]{true,false}){
                    int stream=high?12:13;
                    int size=high?16:8;
                    M17Test.send(server,other.voice(stream,12,false,high,new byte[size]));
                    expect("12/0");
                    M17Test.send(server,second.voice(stream,0,false,high,new byte[size]));
                    M17Test.send(server,other.voice(stream,13,true,high,new byte[size]));
                    M17Test.send(server,second.voice(stream,1,true,high,new byte[size]));
                    expect("13/0");expect("end");expect("0/0");expect("1/0");expect("end");
                }
                for(boolean high:new boolean[]{true,false}){
                    int stream=high?14:15;
                    byte[] voice=new byte[high?16:8];
                    M17Test.send(server,other.voice(stream,12,false,high,voice));
                    expect("12/0");
                    M17Test.send(server,second.voice(stream,2,true,high,voice));
                    M17Test.send(server,second.voice(stream,1,false,high,voice));
                    M17Test.send(server,other.voice(stream,13,true,high,voice));
                    expect("13/0");expect("end");expect("1/0");expect("2/0");expect("end");
                }
                System.out.println("PASS M17 UDP reversed pair before delayed end, missing zero, both rates");
                System.out.println("PASS M17 loopback two-packet replies across late caller endings at both voice rates");
                System.out.println("PASS M17 UDP missing end and zero, shared stream ID, reversed and duplicate packets at both Codec2 rates");
                System.out.println("PASS M17 UDP missing terminator, two stations sharing stream ID and reversed opening");
            }
            active=false;client.wake();task.get(1,TimeUnit.SECONDS);
            p.setLength(64);server.receive(p);
            assert Arrays.equals(Arrays.copyOf(p.getData(),p.getLength()),fusion?y.unlink():m.disconnect());
            assert events.isEmpty();
            System.out.println("PASS "+(fusion?"YSF":"M17")+" UDP wrap, duplicates, silent gap deadline, swapped final speech, end and unlink");
        }
    }
    M17.Frame mf(int id,int seq,boolean end){
        return m.parse(other.voice(id,seq&32767,end,true,new byte[16]),54);
    }
    Ysf.Frame yf(int type,int seq,String caller){
        return new Ysf.Frame(type,seq&127,caller,null);
    }
    void partialOpening(){
        int cases=0;
        for(boolean high:new boolean[]{false,true})for(int first=2;first<=4;first++)
        for(int fill=1;fill<first;fill++)for(int arrival:new int[]{54,55,56,109,110}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            byte[] data=new byte[high?16:8];
            s.accept(m.parse(other.voice(8,first,false,high,data),54),0);
            s.accept(m.parse(other.voice(8,fill,false,high,data),54),arrival);
            if(arrival<55)assert events.isEmpty()&&s.waitMillis(arrival)==55-arrival;
            else assert s.pendingCount()==0;
            s.expire(110);
            List<String> expected=arrival<110?List.of(fill+"/0",first+"/"+(first-fill-1)):List.of(first+"/0");
            assert new ArrayList<>(events).equals(expected):arrival+" ms: "+events+" expected "+expected;
            events.clear();
            cases++;
        }
        for(M17.Frame rejected:new M17.Frame[]{mf(9,1,false),mf(8,1,true),
                m.parse(other.voice(8,1,false,false,new byte[8]),54),mf(8,3,false)}){
            M17Receiver.Stream guarded=new M17Receiver.Stream(this);
            guarded.accept(mf(8,3,false),0);
            guarded.accept(rejected,55);
            assert new ArrayList<>(events).equals(List.of("3/0")):events;
            assert guarded.current.stream==8&&guarded.current.high;
            events.clear();
        }
        // Packet zero never arrived. Recover the hole between one and three.
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(8,3,false),0);
        s.accept(mf(8,1,false),20);
        s.accept(mf(8,2,false),55);
        assert new ArrayList<>(events).equals(List.of("1/0","2/0","3/0")):events;
        events.clear();
        YsfReceiver.Stream y=new YsfReceiver.Stream(this);
        y.accept(yf(Ysf.VOICE,2,"K1XYZ"),0);
        y.accept(yf(Ysf.VOICE,4,"K1XYZ"),0);
        y.accept(yf(Ysf.VOICE,3,"K1XYZ"),85);
        assert new ArrayList<>(events).equals(List.of("2/0","3/0","4/0")):events;
        System.out.println("PASS "+cases+" partial M17 openings at both rates and interior M17 and Fusion repairs");
    }
    void terminalOpeningRace(){
        int cases=0;
        for(boolean high:new boolean[]{true,false})for(int last=1;last<=4;last++)
        for(int voice=0;voice<last;voice++)for(int late=0;late<55;late++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            byte[] data=new byte[high?16:8];
            s.accept(m.parse(other.voice(8,last,true,high,data),54),0);
            assert events.isEmpty();
            s.accept(m.parse(other.voice(8,voice,false,high,data),54),55+late);
            assert new ArrayList<>(events).equals(List.of(voice+"/0",last+"/"+(last-voice-1),"end")):events;
            assert s.waitMillis(110)==Long.MAX_VALUE;
            events.clear();cases++;
        }
        for(int last=2;last<=3;last++)for(int voice=1;voice<last;voice++)for(int late=0;late<85;late++){
            YsfReceiver.Stream y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.END,last,"K1XYZ"),0);
            assert events.isEmpty();
            y.accept(yf(Ysf.VOICE,voice,"K1XYZ"),85+late);
            assert new ArrayList<>(events).equals(List.of(voice+"/0","end")):events;
            assert y.waitMillis(170)==Long.MAX_VALUE;
            events.clear();cases++;
        }
        // Never attach an expired end to a new stream, rate or caller.
        for(M17.Frame voice:new M17.Frame[]{mf(9,0,false),m.parse(other.voice(8,0,false,false,new byte[8]),54),mf(8,0,false)}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(8,1,true),0);
            s.accept(voice,voice.stream==8&&voice.high?110:55);
            assert s.current==voice&&new ArrayList<>(events).equals(List.of("0/0")):events;
            events.clear();
        }
        for(String caller:new String[]{"K1ABC","K1XYZ"}){
            YsfReceiver.Stream y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.END,2,"K1XYZ"),0);
            y.accept(yf(Ysf.VOICE,1,caller),caller.equals("K1XYZ")?170:85);
            assert y.current.caller.equals(caller)&&new ArrayList<>(events).equals(List.of("1/0")):events;
            events.clear();
        }
        System.out.println("PASS "+cases+" terminal-first M17 and Fusion replies at the reorder deadline");
    }
    void openingAtDeadline(){
        for(int delay=0;delay<=85;delay++){
            YsfReceiver.Stream y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.VOICE,2,"K1XYZ"),0);
            y.accept(yf(Ysf.VOICE,1,"K1XYZ"),85+delay);
            assert new ArrayList<>(events).equals(delay<85?List.of("1/0","2/0"):List.of("2/0")):events;
            events.clear();
            if(delay>55)continue;
            for(boolean high:new boolean[]{true,false}){
                M17Receiver.Stream s=new M17Receiver.Stream(this);
                s.accept(m.parse(other.voice(8,1,false,high,new byte[high?16:8]),54),0);
                s.accept(m.parse(other.voice(8,0,false,high,new byte[high?16:8]),54),55+delay);
                assert new ArrayList<>(events).equals(delay<55?List.of("0/0","1/0"):List.of("1/0")):events;
                events.clear();
            }
        }
        M17Receiver.Stream race=new M17Receiver.Stream(this);
        race.accept(mf(8,1,false),0);
        race.accept(mf(9,0,false),20);
        race.accept(mf(9,1,false),25);
        race.accept(mf(10,0,false),35);
        race.accept(mf(10,1,false),40);
        race.accept(mf(8,0,false),55);
        race.expire(300);
        assert new ArrayList<>(events).equals(List.of("0/0","1/0")):events;
        assert race.current.stream==8;
        System.out.println("PASS 198 M17 and Fusion opening races including expiry at both M17 rates");
    }
    void openings()throws Exception{
        String a="K1XYZ",b="K1ABC";
        for(int delay=0;delay<85;delay++){
            for(boolean last:new boolean[]{true,false}){
                YsfReceiver.Stream r=new YsfReceiver.Stream(this);
                r.accept(yf(Ysf.HEADER,0,a),0);
                r.accept(yf(last?Ysf.END:Ysf.VOICE,2,a),5);
                r.accept(yf(last?Ysf.END:Ysf.VOICE,2,a),5+delay);
                assert r.waitMillis(5+delay)==85-delay&&events.isEmpty();
                r.accept(yf(Ysf.VOICE,1,a),5+delay);
                expect("1/0");
                if(!last){expect("2/0");r.accept(yf(Ysf.END,3,a),100);}
                expect("end");
                if(delay>=55)continue;
                M17Receiver.Stream s=new M17Receiver.Stream(this);
                s.accept(mf(8,1,last),0);s.accept(mf(8,1,last),delay);
                assert s.waitMillis(delay)==55-delay&&events.isEmpty();
                s.accept(mf(8,0,false),delay);
                expect("0/0");expect("1/0");
                if(!last)s.end(100);
                expect("end");
            }
        }
        assert activityCount==140;
        System.out.println("PASS YSF and M17 opening inversions at all 140 delays, duplicated second packets and short calls");
        YsfReceiver.Stream r=new YsfReceiver.Stream(this);
        r.accept(yf(Ysf.VOICE,2,a),0);r.expire(85);
        r.accept(yf(Ysf.VOICE,1,a),86);r.end(100);
        expect("2/0");expect("end");
        r.accept(yf(Ysf.END,2,b),101);r.expire(186);
        assert events.isEmpty()&&r.waitMillis(186)==Long.MAX_VALUE;
        r.accept(yf(Ysf.VOICE,2,b),200);
        r.accept(yf(Ysf.HEADER,0,a),210); // delayed former caller
        r.accept(yf(Ysf.VOICE,1,b),220);r.end(230);
        expect("1/0");expect("2/0");expect("end");
        r.accept(yf(Ysf.VOICE,2,a),800);
        r.accept(yf(Ysf.HEADER,0,b),810);
        r.accept(yf(Ysf.VOICE,1,a),820); // late after explicit handoff
        r.accept(yf(Ysf.VOICE,1,b),830);
        assert r.current!=null&&r.current.caller.equals(b);
        r.end(840);expect("1/0");expect("end");
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(8,1,false),0);s.accept(mf(9,0,false),10);
        s.accept(m.parse(other.voice(8,0,false,false,new byte[8]),54),20);
        s.expire(55);s.accept(mf(8,0,false),56);s.end(57);
        expect("1/0");expect("end");
        s.accept(mf(10,1,true),100);s.expire(155);
        s.accept(mf(11,1,false),160);s.end(161);s.expire(220);
        assert events.isEmpty()&&s.waitMillis(220)==Long.MAX_VALUE;
        System.out.println("PASS opening deadlines, late originals, caller changes, codec isolation, stray ends and disconnect");
    }
    void boundaries()throws Exception{
        for(int n=0;n<32768;n++){
            M17Receiver.Stream r=new M17Receiver.Stream(this);
            r.accept(mf(8,n,false),0);
            r.accept(mf(8,n+2,true),40);
            r.accept(mf(8,n+2,true),72);
            assert r.waitMillis(72)==23;
            r.accept(mf(8,n+1,false),73);
            for(int i=0;i<3;i++)expect(((n+i)&32767)+"/0");
            expect("end");
            assert r.waitMillis(73)==Long.MAX_VALUE;
        }
        String a="K1XYZ",b="K1ABC";
        for(int n=0;n<128;n++){
            YsfReceiver.Stream r=new YsfReceiver.Stream(this);
            r.accept(yf(Ysf.VOICE,n,a),0);
            r.accept(yf(Ysf.END,n+2,a),100);
            r.accept(yf(Ysf.END,n+2,a),180);
            assert r.waitMillis(180)==5;
            r.accept(yf(Ysf.VOICE,n+1,a),181);
            expect(n+"/0");expect(((n+1)&127)+"/0");expect("end");
        }
        System.out.println("PASS M17 and YSF reordered final voice at 32896 sequence offsets with duplicate ends");
        YsfReceiver.Stream r=new YsfReceiver.Stream(this);
        r.accept(yf(Ysf.VOICE,7,a),0);
        r.accept(yf(Ysf.VOICE,9,a),100);
        r.accept(yf(Ysf.HEADER,0,b),105);
        r.accept(yf(Ysf.VOICE,1,b),110);
        r.accept(yf(Ysf.HEADER,0,a),120);
        r.accept(yf(Ysf.VOICE,8,a),125);
        r.accept(yf(Ysf.VOICE,2,b),210);
        r.accept(yf(Ysf.END,3,b),310);
        expect("7/0");expect("end");expect("1/0");expect("2/0");expect("end");
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(1,0,false),0);s.accept(mf(1,2,false),40);
        s.accept(mf(2,1,false),60);
        s.expire(95);
        s.accept(mf(1,1,false),96);
        s.accept(mf(1,4,false),120);
        s.end(130);s.expire(1200);
        expect("0/0");expect("2/1");expect("end");
        assert events.isEmpty();
        System.out.println("PASS YSF delayed header isolation, pending voice discarded on handoff, M17 overlap, loss and disconnect");
    }
    void burst(boolean fusion,int start,int[] order)throws Exception{
        int mask=fusion?127:32767;
        M17Receiver.Stream m17=new M17Receiver.Stream(this);
        YsfReceiver.Stream ysf=new YsfReceiver.Stream(this);
        if(fusion)ysf.accept(yf(Ysf.VOICE,start,"K1XYZ"),0);
        else m17.accept(mf(8,start,false),0);
        expect(start+"/0");
        int now=10;
        for(int i:order){
            for(int duplicate=0;duplicate<2;duplicate++){
                if(fusion)ysf.accept(yf(i==4?Ysf.END:Ysf.VOICE,start+i,"K1XYZ"),now++);
                else m17.accept(mf(8,start+i,i==4),now++);
            }
        }
        for(int i=1;i<=(fusion?3:4);i++)expect(((start+i)&mask)+"/0");
        expect("end");assert events.isEmpty();
    }
    void retired()throws Exception{
        M17Receiver.Stream m17=new M17Receiver.Stream(this);
        YsfReceiver.Stream ysf=new YsfReceiver.Stream(this);
        for(int i=0;i<3;i++){
            int now=80*i;
            m17.accept(mf(11+i,0,false),now);
            m17.accept(mf(11+i,1,true),now+40);
            expect("0/0");expect("1/0");expect("end");
            String caller="K"+(i+1)+"XYZ";
            ysf.accept(yf(Ysf.HEADER,0,caller),now);
            ysf.accept(yf(Ysf.VOICE,1,caller),now+10);
            ysf.accept(yf(Ysf.END,2,caller),now+40);
            expect("1/0");expect("end");
        }
        m17.accept(mf(11,0,false),220);
        ysf.accept(yf(Ysf.VOICE,1,"K1XYZ"),220);
        assert events.isEmpty():"retired stream reopened "+events;
        // The same M17 stream ID from a different station is unrelated.
        M17 remote=new M17("W2XYZ",'D',"M17-M17",'C');
        m17.accept(m.parse(remote.voice(11,0,false,true,new byte[16]),54),240);
        assert m17.current.caller.equals("W2XYZ");
        m17.end(260);expect("0/0");expect("end");
        m17.accept(mf(11,0,false),1539);assert events.isEmpty();
        m17.accept(mf(11,0,false),1540);expect("0/0");
        ysf.accept(yf(Ysf.HEADER,0,"K1XYZ"),250);
        ysf.accept(yf(Ysf.VOICE,1,"K1XYZ"),260);expect("1/0");
        ysf.accept(yf(Ysf.HEADER,0,"K2XYZ"),270);
        assert ysf.current!=null&&events.isEmpty();
        ysf.end(290);expect("end");
        ysf.accept(yf(Ysf.VOICE,1,"K2XYZ"),619);assert events.isEmpty();
        ysf.accept(yf(Ysf.VOICE,1,"K2XYZ"),620);expect("1/0");
        System.out.println("PASS M17 and Fusion three rapid callers, late streams, matching IDs, explicit header restart and expiry");
    }
    void fusionFinal()throws Exception{
        String a="K1XYZ",b="W2XYZ";
        int cases=0,missed=0;
        for(int start:new int[]{10,126,127})for(int delay=0;delay<85;delay++)
        for(int header=0;header<4;header++)for(boolean reversed:new boolean[]{true,false})
        for(boolean voiceFirst:new boolean[]{true,false}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,start,a),0);
            Ysf.Frame first=yf(Ysf.VOICE,reversed?2:1,b);
            if(voiceFirst)s.accept(first,100);
            s.accept(yf(Ysf.END,start+2,a),100);
            for(int i=0;i<3;i++){
                if(header==i){
                    s.accept(yf(Ysf.HEADER,0,b),100);
                    s.accept(yf(Ysf.HEADER,0,b),100);
                }
                if(i==0)s.accept(first,100);
                if(i==1)s.accept(yf(Ysf.VOICE,reversed?1:2,b),100);
            }
            s.accept(yf(Ysf.VOICE,start+1,a),100+delay);
            s.accept(yf(Ysf.END,3,b),200);
            s.expire(500);
            if(!new ArrayList<>(events).equals(Arrays.asList(start+"/0",((start+1)&127)+"/0","end","1/0","2/0","end")))missed++;
            events.clear();cases++;
        }
        assert missed==0:"lost audio in "+missed+" of "+cases+" Fusion handoffs";
        System.out.println("PASS "+cases+" Fusion late final voice cases with reordered replies, missing or duplicate headers and wrap");
    }
    int fusionOrders(int[] order,int start){
        if(start<order.length){
            int count=0;
            for(int i=start;i<order.length;i++){
                int save=order[i];order[i]=order[start];order[start]=save;
                count+=fusionOrders(order,start+1);
                order[start]=order[i];order[i]=save;
            }
            return count;
        }
        YsfReceiver.Stream s=new YsfReceiver.Stream(this);
        s.accept(yf(Ysf.VOICE,12,"K1XYZ"),0);
        s.accept(yf(Ysf.END,14,"K1XYZ"),100);
        int now=102;
        for(int k:order){
            Ysf.Frame f=k==4?yf(Ysf.VOICE,13,"K1XYZ"):
                yf(k==0?Ysf.HEADER:k==3?Ysf.END:Ysf.VOICE,k,"W2XYZ");
            s.accept(f,now++);s.accept(f,now++);
        }
        s.expire(500);
        assert new ArrayList<>(events).equals(Arrays.asList("12/0","13/0","end","1/0","2/0","end")):
            Arrays.toString(order)+" "+events;
        events.clear();return 1;
    }
    void announcedFusion(boolean returning){
        // The final burst of A is still in flight. B's header identifies
        // the next caller even if burst three or the end gets there first.
        int cases=0,missed=0;
        for(int a=1;a<=4;a++)for(int b=1;b<=4;b++)for(int c=1;c<=4;c++){
            if(a==b||b==c||a==c)continue;
            int[] order={a,b,c,10-a-b-c};
            for(int split=1;split<=4;split++)for(int delay=0;delay<85;delay++){
                YsfReceiver.Stream s=new YsfReceiver.Stream(this);
                if(returning){
                    s.accept(yf(Ysf.VOICE,8,"W2XYZ"),0);
                    s.accept(yf(Ysf.END,9,"W2XYZ"),10);
                    s.accept(yf(Ysf.HEADER,0,"K1XYZ"),20);
                }
                s.accept(yf(Ysf.VOICE,12,"K1XYZ"),30);
                s.accept(yf(Ysf.END,14,"K1XYZ"),100);
                s.accept(yf(Ysf.HEADER,0,"W2XYZ"),100);
                for(int i=0;i<4;i++){
                    int now=i<split?100:100+delay;
                    int n=order[i];
                    Ysf.Frame f=yf(n==4?Ysf.END:Ysf.VOICE,n,"W2XYZ");
                    s.accept(f,now);s.accept(f,now);
                    if(i+1==split)s.accept(yf(Ysf.VOICE,13,"K1XYZ"),100+delay);
                }
                s.expire(400);
                List<String> expected=returning?
                    Arrays.asList("8/0","end","12/0","13/0","end","1/0","2/0","3/0","end"):
                    Arrays.asList("12/0","13/0","end","1/0","2/0","3/0","end");
                if(!new ArrayList<>(events).equals(expected))missed++;
                cases++;events.clear();
            }
        }
        assert missed==0:"lost or reordered announced Fusion replies "+missed+" of "+cases;
        System.out.println("PASS "+cases+" announced Fusion replies across overlapping endings, all orders and duplicates, returning="+returning);
    }
    void shortFusion(){
        int count=fusionOrders(new int[]{0,1,2,3,4},0);
        assert count==120;
        for(int n:new int[]{2,3}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.END,n,"W2XYZ"),0);
            s.accept(yf(Ysf.END,n,"W2XYZ"),84);
            assert s.waitMillis(84)==1;
            s.expire(85);
            assert events.isEmpty()&&s.waitMillis(85)==Long.MAX_VALUE;
            s.accept(yf(Ysf.END,n,"W2XYZ"),100);
            s.accept(yf(Ysf.VOICE,5,"W2XYZ"),101);
            assert "5/0".equals(events.poll())&&events.isEmpty();
        }
        System.out.println("PASS 120 two-packet Fusion reply orders across overlapping endings and orphan terminal isolation");
    }
    void fusionFinalGuards()throws Exception{
        String a="K1XYZ",b="W2XYZ",c="K3XYZ";
        for(int mode=0;mode<5;mode++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,30,a),0);expect("30/0");
            s.accept(yf(Ysf.END,32,a),100);
            s.accept(yf(Ysf.HEADER,0,b),110);
            s.accept(yf(Ysf.VOICE,1,c),111);
            s.accept(yf(Ysf.HEADER,0,a),112);
            if(mode!=0)s.accept(yf(Ysf.VOICE,2,b),120);
            s.accept(yf(Ysf.HEADER,0,b),130);
            assert s.waitMillis(184)==1&&events.isEmpty();
            if(mode==1)s.end(184);
            else if(mode==2)s.accept(yf(Ysf.VOICE,31,a),184);
            else s.expire(185);
            if(mode==2)expect("31/0");
            expect("end");
            if(mode>=2){
                assert s.waitMillis(185)==20;
                // At 205 ms either the read or expiry can win. Once
                // expiry has emitted packet two, never replay packet one.
                if(mode==4)s.expire(205);
                s.accept(yf(Ysf.VOICE,1,b),mode==3?204:205);
                if(mode!=4)expect("1/0");
                expect("2/0");assert s.current.caller.equals(b);
                s.accept(yf(Ysf.END,3,b),210);expect("end");
            }
            s.expire(500);
            assert events.isEmpty()&&s.waitMillis(500)==Long.MAX_VALUE;
        }
        System.out.println("PASS Fusion original opening and ending deadlines, duplicate headers, third caller isolation and cancellation");
    }
    void fusionGuards()throws Exception{
        String a="K1XYZ",b="W2XYZ",c="K3XYZ";
        // A retired header must not preempt ongoing voice or replace
        // a different station already waiting behind the final gap.
        for(int delay=0;delay<200;delay++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,8,a),0);
            s.accept(yf(Ysf.END,9,a),10);
            s.accept(yf(Ysf.VOICE,12,b),20);
            s.accept(yf(Ysf.HEADER,0,a),20+delay);
            assert s.current!=null&&s.current.caller.equals(b);
            s.accept(yf(Ysf.END,14,b),21+delay);
            s.accept(yf(Ysf.HEADER,0,c),22+delay);
            s.accept(yf(Ysf.VOICE,1,c),23+delay);
            s.accept(yf(Ysf.HEADER,0,a),24+delay);
            s.accept(yf(Ysf.VOICE,13,b),25+delay);
            assert s.current!=null&&s.current.caller.equals(c);
            expect("8/0");expect("end");expect("12/0");expect("13/0");expect("end");expect("1/0");
            assert events.isEmpty();
        }
        for(int mode=0;mode<9;mode++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,10,a),0);expect("10/0");
            s.accept(yf(Ysf.VOICE,1,b),10);
            if(mode==0)s.accept(yf(Ysf.VOICE,1,b),30);
            if(mode==1)s.accept(yf(Ysf.VOICE,2,c),30);
            if(mode==2)s.accept(yf(Ysf.VOICE,2,b),195);
            if(mode==3)s.accept(yf(Ysf.VOICE,3,b),30);
            if(mode>=4)s.accept(yf(Ysf.VOICE,2,b),30);
            if(mode==4){s.accept(yf(Ysf.VOICE,11,a),110);expect("11/0");}
            if(mode==5){s.end(120);expect("end");}
            if(mode==6){s.accept(yf(Ysf.HEADER,0,c),120);expect("end");}
            if(mode==7){s.expire(1000);expect("end");}
            if(mode==8){
                s.accept(yf(Ysf.VOICE,10,a),100);
                assert s.waitMillis(100)==100;s.expire(200);
                expect("end");expect("1/0");expect("2/0");
                s.accept(yf(Ysf.VOICE,11,a),210);
                s.accept(yf(Ysf.HEADER,0,a),220);
                assert s.current.caller.equals(b);
            }
            s.expire(510);assert events.isEmpty():"collision "+mode;
            if(mode<5)assert s.current.caller.equals(a);
        }
        for(boolean header:new boolean[]{false,true})for(int offset=0;offset<100;offset++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,10,a),0);expect("10/0");
            s.accept(yf(Ysf.VOICE,1,b),10);
            s.accept(header?yf(Ysf.HEADER,0,b):yf(Ysf.END,11,a),10+offset);
            s.accept(yf(Ysf.VOICE,2,b),110);
            s.accept(yf(Ysf.END,3,b),210);
            s.expire(300);
            expect("end");expect("1/0");expect("2/0");expect("end");
            assert events.isEmpty()&&s.current==null;
        }
        for(int offset=0;offset<85;offset++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,10,a),0);expect("10/0");
            s.accept(yf(Ysf.VOICE,2,b),10);
            s.accept(yf(Ysf.HEADER,0,b),10+offset);expect("end");
            assert s.waitMillis(10+offset)==85-offset;
            s.accept(yf(Ysf.VOICE,1,b),94);
            expect("1/0");expect("2/0");
            assert events.isEmpty()&&s.current.caller.equals(b);
        }
        System.out.println("PASS Fusion overlap, retired caller, late header or end, duplicate, timeout and disconnect");
    }
    void delayedFusionEnd()throws Exception{
        for(int first:new int[]{1,2})for(int jitter=0;jitter<100;jitter++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,"K1XYZ"),0);
            s.accept(yf(Ysf.VOICE,first,"W2XYZ"),10);
            int late=10+85+(first==1?100:0)+jitter;
            s.accept(yf(Ysf.END,78,"K1XYZ"),late);
            s.accept(yf(Ysf.END,78,"K1XYZ"),late);
            s.accept(yf(Ysf.VOICE,3,"W2XYZ"),late);
            s.expire(late+85);
            s.accept(yf(Ysf.END,4,"W2XYZ"),late+100);
            assert new ArrayList<>(events).equals(List.of("77/0","end",first+"/0","3/"+(2-first),"end")):
                first+" at "+late+" ms: "+events;
            events.clear();
        }
        System.out.println("PASS 200 Fusion replies with a late previous end and one missing voice packet");
    }
    void fusionReplyDeadlines()throws Exception{
        String a="K1XYZ",b="W2XYZ";
        int cases=0;
        for(int missing:new int[]{2,3})for(int arrival=116;arrival<200;arrival++)
        for(boolean end:new boolean[]{false,true})for(int fill:new int[]{-1,0,1}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,a),0);
            s.accept(yf(Ysf.VOICE,1,b),1);
            if(missing==3)s.accept(yf(Ysf.VOICE,2,b),80);
            Ysf.Frame after=yf(Ysf.VOICE,missing+1,b);
            s.accept(after,arrival);s.accept(after,Math.min(199,arrival+12));
            if(end)s.accept(yf(Ysf.END,78,a),199);
            int handoff=end?199:200;
            s.expire(handoff);
            List<String> wanted=new ArrayList<>(Arrays.asList("77/0","end","1/0"));
            if(missing==3)wanted.add("2/0");
            assert new ArrayList<>(events).equals(wanted):events;
            int due=arrival+85;
            assert s.waitMillis(handoff)==due-handoff:"expected "+(due-handoff)+" ms, got "+s.waitMillis(handoff);
            if(fill<0)s.expire(due);
            else{
                s.accept(yf(Ysf.VOICE,missing,b),due-fill);
                wanted.add(missing+"/0");
            }
            wanted.add((missing+1)+"/"+(fill<0?1:0));
            s.accept(yf(Ysf.END,missing+2,b),due+1);
            wanted.add("end");
            assert new ArrayList<>(events).equals(wanted):events;
            events.clear();cases++;
        }
        System.out.println("PASS "+cases+" Fusion reply deadlines with lost or delayed END and last-moment speech");
    }
    void partialFusionReply(boolean sweep)throws Exception{
        String a="K1XYZ",b="W2XYZ";
        int missed=0,total=0;
        // Exercise each millisecond of the third packet's confirmation window.
        for(int jitter=sweep?-85:-20;jitter<(sweep?85:1);jitter++)
        for(int first:new int[]{1,2})for(int offset=1;offset<200;offset++)
        for(boolean end:new boolean[]{false,true}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,a),0);
            s.accept(yf(Ysf.VOICE,first,b),offset);
            s.accept(yf(Ysf.VOICE,first,b),offset+1);
            if(end)s.accept(yf(Ysf.END,78,a),offset+5);
            int third=offset+100*(3-first)+jitter;
            s.expire(third-1);
            s.accept(yf(Ysf.VOICE,3,b),third);
            s.accept(yf(Ysf.VOICE,3,b),third+1);
            if(!end&&third<199){
                s.expire(199);assert events.size()==1;assert s.waitMillis(199)==1;s.expire(200);
            }
            s.expire(Math.max(200,third)+85);
            s.accept(yf(Ysf.END,4,b),third+200);
            if(!new ArrayList<>(events).equals(Arrays.asList("77/0","end",first+"/0","3/"+(2-first),"end")))missed++;
            total++;events.clear();
        }
        for(int first:new int[]{1,2}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,a),0);
            s.accept(yf(Ysf.VOICE,first,b),150);
            s.accept(yf(Ysf.END,78,a),155);
            int early=150+100*(3-first)-30;
            s.accept(yf(Ysf.VOICE,3,b),early);
            s.accept(yf(Ysf.VOICE,3-first,b),early+10);
            s.accept(yf(Ysf.END,4,b),early+100);
            expect("77/0");expect("end");expect("1/0");expect("2/0");expect("3/0");expect("end");
            assert events.isEmpty();
            s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,a),0);
            s.accept(yf(Ysf.VOICE,first,b),150);
            s.accept(yf(Ysf.END,78,a),155);
            s.accept(yf(Ysf.END,78,a),early+20);
            s.accept(yf(Ysf.VOICE,3,b),early+30);
            s.expire(early+115);
            expect("77/0");expect("end");expect(first+"/0");expect("3/"+(2-first));
            assert events.isEmpty();
        }
        assert missed==0:"missing Fusion speech in "+missed+" of "+total;
        for(int mode=0;mode<6;mode++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,a),0);
            s.accept(yf(Ysf.VOICE,2,b),5);
            if(mode==0)s.accept(yf(Ysf.VOICE,3,"K3ABC"),105);
            if(mode==1)s.accept(yf(Ysf.END,3,b),105);
            if(mode==2)s.accept(yf(Ysf.VOICE,3,b),190); // expired
            if(mode==3)s.accept(yf(Ysf.VOICE,2,b),105);
            if(mode==4){
                s.accept(yf(Ysf.VOICE,3,b),105);
                s.accept(yf(Ysf.VOICE,78,a),140);
            }
            if(mode==5){s.accept(yf(Ysf.VOICE,3,b),105);s.end(150);}
            s.expire(500);
            assert events.remove().equals("77/0");
            if(mode==4)assert events.remove().equals("78/0");
            if(mode==5)assert events.remove().equals("end");
            assert events.isEmpty():"stale partial reply "+mode;
        }
        System.out.println("PASS "+total+" Fusion replies with packet one or two lost, delayed or absent prior end");
    }
    void fusionReply()throws Exception{
        int missed=0;
        for(int delay=0;delay<200;delay++)for(boolean swap:new boolean[]{false,true})
        for(boolean shortCall:new boolean[]{false,true}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,77,"K1XYZ"),0);expect("77/0");
            int second=delay+(swap?40:100);
            for(int n:swap?new int[]{2,1}:new int[]{1,2}){
                Ysf.Frame f=yf(shortCall&&n==2?Ysf.END:Ysf.VOICE,n,"W2XYZ");
                int time=(n==2)==swap?delay:second;
                s.accept(f,time);s.accept(f,time);
            }
            if(second<200){
                s.expire(199);assert events.isEmpty();
                s.expire(200);
            }
            if(!shortCall)s.accept(yf(Ysf.END,3,"W2XYZ"),Math.max(200,second)+10);
            if(events.size()!=(shortCall?3:4)){events.clear();missed++;continue;}
            expect("end");expect("1/0");if(!shortCall)expect("2/0");expect("end");
            assert s.current==null&&s.waitMillis(400)==Long.MAX_VALUE;
        }
        assert missed==0:"missing Fusion openings "+missed;
        System.out.println("PASS 800 rapid Fusion replies, missing header and end, inverted starts, duplicates and short calls");
    }
    void fusionLateHeader()throws Exception{
        String caller="K1XYZ";
        for(int delay=0;delay<85;delay++)for(boolean fresh:new boolean[]{false,true}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            Ysf.Frame first=new Ysf.Frame(Ysf.VOICE,1,caller,new byte[245]);
            s.accept(first,0);expect("1/0");
            s.accept(yf(Ysf.VOICE,2,caller),100);expect("2/0");
            s.accept(yf(Ysf.END,4,caller),300);
            long t=300+delay;
            s.accept(yf(Ysf.HEADER,0,caller),t);
            s.accept(yf(Ysf.HEADER,0,caller),t);
            s.accept(first,t);
            assert events.isEmpty()&&s.waitMillis(t)==85-delay:"header cut off pending voice "+delay+" "+events;
            if(fresh){
                byte[] changed=new byte[245];changed[0]=1;
                s.accept(new Ysf.Frame(Ysf.VOICE,1,caller,changed),t);
                expect("end");expect("1/0");
                s.accept(yf(Ysf.END,2,caller),t);
            }else{
                s.accept(yf(Ysf.VOICE,3,caller),t);
                expect("3/0");
            }
            expect("end");assert events.isEmpty()&&s.waitMillis(t)==Long.MAX_VALUE;
        }
        System.out.println("PASS 170 delayed Fusion headers, duplicates, interrupted tails and immediate rekeys");
    }
    void fusionRekeyTail(){
        int cases=0;
        String call="K1XYZ";
        for(int seq=5;seq<=123;seq++)for(int delay:new int[]{0,84,85,-1})
        for(boolean reverse:new boolean[]{false,true})for(int split=0;split<=2;split++){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,seq,call),0);
            s.accept(yf(Ysf.END,seq+2,call),200);
            s.accept(yf(Ysf.HEADER,0,call),200);
            s.accept(yf(Ysf.HEADER,0,call),200);
            assert s.waitMillis(200)==85:"same header cut short the final wait "+events;
            int t=200+(delay<0?85:delay);
            for(int i=0;i<=2;i++){
                if(i==split){
                    if(delay<0)s.expire(t);
                    else s.accept(yf(Ysf.VOICE,seq+1,call),t);
                    // Repeated old speech and END must not advance a new call.
                    s.accept(yf(Ysf.VOICE,seq+1,call),t);
                    s.accept(yf(Ysf.END,seq+2,call),t);
                }
                if(i==2)break;
                Ysf.Frame start=yf(Ysf.VOICE,reverse?2-i:i+1,call);
                s.accept(start,i<split?Math.min(t,201):t);
                s.accept(start,i<split?Math.min(t,201):t);
            }
            s.accept(yf(Ysf.END,3,call),400);
            s.expire(600);
            String result=String.join(" ",events);
            String expected=seq+"/0 "+(delay<0?"":(seq+1)+"/0 ")+"end 1/0 2/0 end";
            assert result.equals(expected):result+" wanted "+expected+" delay "+delay+" split "+split+" reverse "+reverse;
            events.clear();cases++;
        }
        for(boolean cancel:new boolean[]{true,false}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,35,call),0);
            s.accept(yf(Ysf.END,37,call),200);
            s.accept(yf(Ysf.HEADER,0,call),210);
            s.accept(yf(Ysf.END,2,call),220);
            s.accept(yf(Ysf.VOICE,1,call),230);
            if(cancel)s.end(240);
            else s.accept(yf(Ysf.VOICE,36,call),240);
            s.accept(yf(Ysf.VOICE,1,call),250);
            s.expire(600);
            assert String.join(" ",events).equals(cancel?"35/0 end":"35/0 36/0 end 1/0 end"):events;
            assert s.waitMillis(600)==Long.MAX_VALUE;
            events.clear();cases++;
        }
        System.out.println("PASS "+cases+" Fusion same-station rekeys across an outstanding final voice gap");
    }
    void fusionRekey()throws Exception{
        String name="W2XYZ";
        for(int prior=0;prior<128;prior++)for(boolean swap:new boolean[]{false,true}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,prior,name),0);
            s.expire(85);expect(prior+"/0");
            s.accept(yf(Ysf.HEADER,0,name),145);
            s.accept(yf(Ysf.HEADER,0,name),150);
            s.accept(yf(Ysf.VOICE,swap?2:1,name),245);
            s.accept(yf(Ysf.VOICE,swap?1:2,name),285);
            s.accept(yf(Ysf.END,3,name),400);
            s.expire(1500);
            expect("end");expect("1/0");expect("2/0");expect("end");
            assert events.isEmpty();
        }
        for(int prior:new int[]{1,5,30,64,90,126,127}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,prior,name),0);
            s.accept(yf(Ysf.HEADER,0,name),20);
            s.accept(yf(Ysf.VOICE,prior+1,name),100);
            s.accept(yf(Ysf.END,prior+2,name),200);
            expect(prior+"/0");expect(((prior+1)&127)+"/0");expect("end");
            assert events.isEmpty();
        }
        System.out.println("PASS Fusion same-caller restart with missing end at 128 sequence offsets, reversed opening and duplicate header isolation");
    }
    void rapidM17()throws Exception{
        for(int delay=0;delay<200;delay++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            s.accept(mf(2,0,false),delay);
            s.accept(mf(2,0,false),delay);
            s.accept(mf(2,1,false),delay+40);
            s.accept(mf(2,2,true),delay+80);
            if(delay<120){
                assert s.waitMillis(delay+80)==120-delay;
                s.expire(199);assert events.isEmpty();
            }
            s.expire(300);
            expect("end");expect("0/0");expect("1/0");expect("2/0");expect("end");
            s.accept(mf(1,13,true),310);
            assert events.isEmpty()&&s.current==null;
        }
        System.out.println("PASS M17 lost end and rapid reply at every offset below 200 ms");
    }
    void missingZero()throws Exception{
        int lost=0;
        for(int start=0;start<1000;start++)for(boolean high:new boolean[]{true,false}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            for(int i=1;i<=3;i++){
                M17.Frame f=m.parse(other.voice(2,i,i==3,high,new byte[high?16:8]),54);
                s.accept(f,start+40*(i-1));s.accept(f,start+40*(i-1));
            }
            if(start+80<200){s.expire(199);assert events.isEmpty();}
            s.expire(Math.max(200,start+80));
            if(events.size()!=5){events.clear();lost++;continue;}
            expect("end");expect("1/0");expect("2/0");expect("3/0");expect("end");
            assert s.current==null&&events.isEmpty();
        }
        assert lost==0:"lost replies "+lost;
        System.out.println("PASS 2000 M17 missing end and missing packet zero cases at both Codec2 rates");
    }
    void m17ReplyDeadlines()throws Exception{
        for(boolean high:new boolean[]{true,false})for(int fill:new int[]{-1,199,200}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            byte[] audio=new byte[high?16:8];
            for(int n:new int[]{0,2,4}){
                M17.Frame f=m.parse(other.voice(2,n,n==4,high,audio),54);
                s.accept(f,10+40*n);
                s.accept(f,15+40*n);
            }
            if(fill>=0)s.accept(m.parse(other.voice(2,1,false,high,audio),54),fill);
            if(fill<200)assert events.isEmpty();
            s.expire(200);
            List<String> wanted=fill<0?Arrays.asList("end","0/0","2/1"):
                Arrays.asList("end","0/0","1/0","2/0");
            assert new ArrayList<>(events).equals(wanted):events;
            events.clear();
            assert s.waitMillis(200)==25:s.waitMillis(200);
            s.accept(m.parse(other.voice(2,3,false,high,audio),54),224);
            expect("3/0");expect("4/0");expect("end");
            assert events.isEmpty()&&s.waitMillis(225)==Long.MAX_VALUE;
        }
        System.out.println("PASS M17 independent reply deadlines, duplicates and last-moment speech at both rates");
    }
    void partialM17()throws Exception{
        M17 second=new M17("W2XYZ",'D',"M17-M17",'C');
        int total=0,lost=0;
        for(boolean high:new boolean[]{true,false})for(int[] seq:new int[][]{
                {2,3,4},{1,3,4},{1,2,4},{2,4,5},{2,3,5}}){
            int last=seq[2],previous=seq[0]-1;
            M17.Frame[] frames=new M17.Frame[last+1];
            List<String> wanted=new ArrayList<>();
            wanted.add("12/0");wanted.add("end");
            for(int n:seq){
                frames[n]=m.parse(second.voice(1,n,n==last,high,new byte[high?16:8]),54);
                wanted.add(n+"/"+(n-previous-1));previous=n;
            }
            wanted.add("end");
            for(int start=1;start<1000;start++){
                M17Receiver.Stream s=new M17Receiver.Stream(this);
                s.accept(mf(1,12,false),0);
                long at=start;
                for(int n:seq){
                    at=start+40*(n-seq[0]);
                    s.accept(frames[n],at);s.accept(frames[n],at+1);
                }
                if(at<198){s.expire(199);assert events.size()==1;}
                s.expire(Math.max(at,200));s.expire(Math.max(at,200)+55);
                if(!new ArrayList<>(events).equals(wanted))lost++;
                events.clear();total++;
            }
        }
        assert lost==0:"missing M17 replies "+lost+" of "+total;
        // Packet five only confirms live, matching speech before expiry.
        for(int guard=0;guard<6;guard++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            s.accept(mf(2,2,false),10);
            s.accept(mf(2,guard==0?2:4,guard==1),90);
            M17 sender=guard==2?second:other;
            boolean high=guard!=3;
            M17.Frame tail=m.parse(sender.voice(guard==4?3:2,5,true,high,new byte[high?16:8]),54);
            s.accept(tail,guard==5?145:130);
            s.expire(300);
            assert events.isEmpty()&&s.current.stream==1:"false handoff "+guard;
        }
        System.out.println("PASS "+total+" M17 lost end, partial replies at both rates");
    }
    void partialReplyGuards()throws Exception{
        for(int mode=0;mode<8;mode++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            s.accept(mf(2,1,mode==0),20);
            s.accept(mf(2,mode==1?1:2,mode==2),60);
            if(mode==3)s.accept(mf(3,3,true),100);
            else if(mode==4)s.accept(m.parse(other.voice(2,3,true,false,new byte[8]),54),100);
            else if(mode==5)s.accept(mf(2,3,true),300);
            else s.accept(mf(2,3,true),100);
            if(mode==6){s.accept(mf(1,13,false),140);expect("13/0");}
            if(mode==7){s.end(130);expect("end");}
            s.expire(500);assert events.isEmpty():"mixed reply "+mode;
            if(mode!=7)assert s.current.stream==1;
        }
        for(int d=0;d<55;d++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            for(int i:new int[]{1,3,2,3})s.accept(mf(2,i,i==3),350);
            assert s.waitMillis(350)==55&&events.isEmpty();
            s.accept(mf(2,0,false),350+d);
            expect("end");expect("0/0");expect("1/0");expect("2/0");expect("3/0");expect("end");
        }
        for(int d=1;d<55;d++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            for(int i=1;i<=3;i++)s.accept(mf(2,i,i==3),20);
            s.accept(mf(1,13,true),21);
            expect("13/0");expect("end");
            assert s.waitMillis(21)==54&&events.isEmpty();
            s.accept(mf(2,0,false),20+d);
            expect("0/0");expect("1/0");expect("2/0");expect("3/0");expect("end");
        }
        for(boolean earlyEnd:new boolean[]{false,true}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            for(int i=2;i<=4;i++)s.accept(mf(2,i,i==4||earlyEnd&&i==3),20);
            if(earlyEnd){
                s.expire(250);assert events.isEmpty()&&s.current.stream==1;
            }else{
                s.accept(mf(1,13,true),21);expect("13/0");expect("end");
                s.expire(75);expect("2/0");expect("3/0");expect("4/0");expect("end");
            }
        }
        System.out.println("PASS M17 delayed zero through 54 ms, duplicate, overlap, codec, source, terminal and expiry guards");
    }
    void rapidGuards()throws Exception{
        for(int mode=0;mode<7;mode++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            s.accept(mf(2,0,false),10);
            if(mode==0)s.accept(mf(2,0,false),20);
            if(mode==1)s.accept(mf(3,1,false),20);
            if(mode==2)s.accept(m.parse(other.voice(2,1,false,false,new byte[8]),54),20);
            if(mode>=3)s.accept(mf(2,1,true),20);
            if(mode==3){s.accept(mf(1,13,false),30);expect("13/0");}
            if(mode==4){s.end(30);expect("end");}
            if(mode==5){
                s.accept(mf(1,13,true),30);expect("13/0");expect("end");
                expect("0/0");expect("1/0");expect("end");
            }
            if(mode==6){s.expire(1100);expect("end");}
            s.expire(400);
            assert events.isEmpty():"overlap "+mode;
            if(mode<4)assert s.current.stream==1;
            else assert s.current==null;
        }
        for(int at=180;at<200;at++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);expect("12/0");
            s.accept(mf(2,1,true),at);
            s.accept(mf(2,0,false),at+40);
            expect("end");expect("0/0");expect("1/0");expect("end");
        }
        System.out.println("PASS M17 rapid reply collision, duplicate, codec, delayed final, disconnect, stale and reversed frames");
    }
    void shortCalls()throws Exception{
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(8,1,false),0);
        s.accept(mf(8,2,true),15);
        s.accept(mf(9,0,false),25);
        assert s.current!=null&&s.current.stream==9:"lost new M17 opening";
        expect("1/0");expect("2/0");expect("end");expect("0/0");
        s.accept(mf(8,0,false),30);s.end(50);expect("end");
        YsfReceiver.Stream y=new YsfReceiver.Stream(this);
        y.accept(yf(Ysf.VOICE,2,"K1XYZ"),0);
        y.accept(yf(Ysf.END,3,"K1XYZ"),15);
        y.accept(yf(Ysf.HEADER,0,"K2XYZ"),25);
        y.accept(yf(Ysf.VOICE,1,"K2XYZ"),30);
        expect("2/0");expect("end");expect("1/0");
        y.accept(yf(Ysf.VOICE,1,"K1XYZ"),40);
        assert y.current.caller.equals("K2XYZ")&&events.isEmpty();
        System.out.println("PASS queued ending before a different caller while first voice is still missing");
    }
    void fusionMiddleAtDeadline()throws Exception{
        int cases=0;
        for(int base:new int[]{10,126,127})for(boolean end:new boolean[]{false,true})
        for(int distance=2;distance<=4;distance++)for(int fill=1;fill<distance;fill++)
        for(int delay:new int[]{0,12,84,85}){
            YsfReceiver.Stream s=new YsfReceiver.Stream(this);
            s.accept(yf(Ysf.VOICE,base,"K1XYZ"),0);
            expect(base+"/0");
            int far=(base+distance)&127,near=(base+fill)&127;
            s.accept(yf(end?Ysf.END:Ysf.VOICE,far,"K1XYZ"),100);
            s.accept(yf(Ysf.VOICE,near,"K1XYZ"),185+delay);
            if(delay<85)expect(near+"/"+(fill-1));
            if(end)expect("end");
            else expect(far+"/"+(distance-1-(delay<85?fill:0)));
            assert events.isEmpty()&&s.pendingCount()==0&&(s.current==null)==end;
            cases++;
        }
        System.out.println("PASS "+cases+" YSF partial repairs at the original deadline and rollover");
    }
    void middleAtDeadline()throws Exception{
        int cases=0;
        for(boolean high:new boolean[]{false,true})for(int base:new int[]{0,32766,32767})
        for(boolean end:new boolean[]{false,true})for(int distance=2;distance<=4;distance++)
        for(int fill=1;fill<distance;fill++)for(int delay:new int[]{0,12,54,55}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            byte[] pcm=new byte[high?16:8];
            s.accept(m.parse(other.voice(8,base,false,high,pcm),54),0);
            expect(base+"/0");
            int far=(base+distance)&32767,near=(base+fill)&32767;
            s.accept(m.parse(other.voice(8,far,end,high,pcm),54),40);
            s.accept(m.parse(other.voice(8,near,false,high,pcm),54),95+delay);
            if(delay<55)expect(near+"/"+(fill-1));
            expect(far+"/"+(distance-1-(delay<55?fill:0)));
            if(end)expect("end");
            assert events.isEmpty()&&s.pendingCount()==0;
            assert (s.current==null)==end;
            cases++;
        }
        System.out.println("PASS "+cases+" M17 partial repairs at the original deadline, both rates and rollover");
    }
    void finalAtDeadline()throws Exception{
        for(int delay:new int[]{-1,0,12})for(int base:new int[]{10,126,127,32766,32767}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(8,base,false),0);expect(base+"/0");
            s.accept(mf(8,base+2,true),40);
            s.accept(mf(8,base+1,false),95+delay);
            expect(((base+1)&32767)+"/0");expect(((base+2)&32767)+"/0");expect("end");
            assert events.isEmpty()&&s.current==null;
            YsfReceiver.Stream y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.VOICE,base,"K1ABC"),0);expect((base&127)+"/0");
            y.accept(yf(Ysf.END,base+2,"K1ABC"),100);
            y.accept(yf(Ysf.VOICE,base+1,"K1ABC"),185+delay);
            expect(((base+1)&127)+"/0");expect("end");
            assert events.isEmpty()&&y.current==null;
        }
        M17 foreign=new M17("K2ABC",'D',"M17-M17",'C');
        for(boolean high:new boolean[]{true,false})for(int kind=0;kind<6;kind++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            byte[] pcm=new byte[high?16:8];
            s.accept(m.parse(other.voice(8,10,false,high,pcm),54),0);
            expect("10/0");
            s.accept(m.parse(other.voice(8,12,true,high,pcm),54),40);
            if(kind==1)s.expire(95);
            boolean mode=kind==2?!high:high;
            M17 sender=kind==3?foreign:other;
            s.accept(m.parse(sender.voice(kind==4?9:8,11,false,mode,new byte[mode?16:8]),54),kind==5?150:95);
            if(kind==0)expect("11/0");
            expect(kind==0?"12/0":"12/1");expect("end");
            if(kind==3||kind==4)expect("11/0"); // New caller or stream only after the old END.
            assert events.isEmpty();
        }
        for(int kind=0;kind<3;kind++){
            YsfReceiver.Stream y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.VOICE,10,"K1ABC"),0);expect("10/0");
            y.accept(yf(Ysf.END,12,"K1ABC"),100);
            if(kind==0)y.expire(185);
            y.accept(yf(Ysf.VOICE,11,kind==1?"K2ABC":"K1ABC"),kind==2?270:185);
            expect("end");
            if(kind==1)expect("11/0");
            assert events.isEmpty();
        }
        System.out.println("PASS M17 and Fusion final speech at timer expiry, including sequence rollover");
    }
    void deadlines()throws Exception{
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(8,0,false),0);expect("0/0");
        s.accept(mf(8,2,false),10);s.accept(mf(8,4,true),30);
        s.accept(mf(8,2,false),64);assert s.waitMillis(64)==1;
        s.expire(65);expect("2/1");assert s.waitMillis(65)==20;
        s.accept(mf(8,3,false),84);expect("3/0");expect("4/0");expect("end");
        s.accept(mf(9,0,false),100);s.accept(mf(9,3,true),110);s.accept(mf(9,4,false),115);
        s.accept(mf(10,0,false),120);
        expect("0/0");assert events.isEmpty()&&s.waitMillis(120)==45;
        s.expire(165);
        expect("3/2");expect("end");expect("0/0");
        assert s.current.stream==10&&events.isEmpty();
        YsfReceiver.Stream y=new YsfReceiver.Stream(this);
        y.accept(yf(Ysf.VOICE,1,"K1XYZ"),0);expect("1/0");
        y.accept(yf(Ysf.END,5,"K1XYZ"),5);
        y.accept(yf(Ysf.VOICE,3,"K1XYZ"),60);
        y.accept(yf(Ysf.VOICE,4,"K1XYZ"),80);
        assert y.waitMillis(89)==1&&events.isEmpty();
        y.expire(90);expect("3/1");expect("4/0");expect("end");
        assert events.isEmpty();
        System.out.println("PASS independent gap deadlines, late packets beyond end, and caller change at the original deadline");
    }
    void earlyM17()throws Exception{
        int tries=0;
        for(int a=0;a<5;a++)for(int b=0;b<5;b++)for(int c=0;c<5;c++)for(int d=0;d<5;d++){
            if(a==b||a==c||b==c||a==d||b==d||c==d)continue;
            for(boolean high:new boolean[]{false,true})for(int delay=0;delay<55;delay++){
                M17Receiver.Stream s=new M17Receiver.Stream(this);
                for(int k:new int[]{a,b,c,d,10-a-b-c-d}){
                    M17.Frame f=m.parse(other.voice(8,k,k==4,high,new byte[high?16:8]),54);
                    s.accept(f,k==a?0:delay);s.accept(f,k==a?0:delay);
                    if(k==a&&a!=0)assert events.isEmpty()&&s.waitMillis(0)==55:"premature "+a+" "+events;
                    if(k==a&&a==0)assert events.size()==1;
                }
                for(int i=0;i<5;i++)expect(i+"/0");
                expect("end");assert events.isEmpty()&&s.waitMillis(60)==Long.MAX_VALUE;
                tries++;
            }
        }
        for(int first=2;first<=4;first++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(8,first,false),0);
            s.accept(mf(8,first,false),45);
            s.accept(mf(8,1,false),54);
            s.expire(55);expect("1/0");expect(first+"/"+(first-2));
            s.accept(mf(8,0,false),56);s.end(60);expect("end");
            s.accept(mf(9,first,true),100);s.expire(155);
            assert s.waitMillis(155)==Long.MAX_VALUE&&events.isEmpty();
        }
        for(int n=1;n<=4;n++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(8,n,true),0);s.accept(mf(8,32767,false),5);
            assert events.isEmpty()&&s.waitMillis(5)==50;
            s.accept(mf(8,5,false),10);expect("5/0");
            s.expire(1010);expect("end");assert events.isEmpty();
        }
        System.out.println("PASS "+tries+" M17 five-packet openings, both rates, duplicates, terminal first and fixed expiry");
    }
    void overtakenReply()throws Exception{
        for(int start:new int[]{1,199,210,800})for(int first=2;first<=4;first++){
            for(int delay=0;delay<55;delay++){
                M17Receiver.Stream s=new M17Receiver.Stream(this);
                s.accept(mf(1,12,false),0);expect("12/0");
                s.accept(mf(2,first,first==4),start);
                s.accept(mf(2,0,false),start+delay);
                for(int n=1;n<=4;n++)if(n!=first)s.accept(mf(2,n,n==4),start+delay);
                s.expire(Math.max(200,start+delay));
                expect("end");
                for(int i=0;i<=4;i++)expect(i+"/0");
                expect("end");assert events.isEmpty();
            }
        }
        M17Receiver.Stream s=new M17Receiver.Stream(this);
        s.accept(mf(1,12,false),0);expect("12/0");
        s.accept(mf(2,3,true),20);s.accept(mf(2,3,true),74);
        s.accept(mf(2,0,false),75);
        s.expire(200);assert events.isEmpty()&&s.current.stream==1;
        s.accept(mf(1,13,true),201);expect("13/0");expect("end");
        System.out.println("PASS 660 M17 reordered replies after missing ends and stale duplicated terminal expiry");
    }
    void lateFinal()throws Exception{
        int cases=0,missed=0;
        M17 second=new M17("W2XYZ",'D',"M17-M17",'C');
        for(boolean high:new boolean[]{false,true})for(int first=0;first<=4;first++)
        for(int delay=0;delay<55;delay++)for(boolean shared:new boolean[]{false,true}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            M17 sender=shared?second:other;
            int id=shared?1:2;
            s.accept(mf(1,12,false),0);
            M17.Frame early=m.parse(sender.voice(id,first,first==4,high,new byte[high?16:8]),54);
            s.accept(early,30);s.accept(early,30);
            s.accept(mf(1,13,true),30+delay);
            s.accept(mf(1,13,true),30+delay);
            for(int i=0;i<=4;i++)if(i!=first)
                s.accept(m.parse(sender.voice(id,i,i==4,high,new byte[high?16:8]),54),30+delay);
            s.expire(400);
            cases++;
            if(!new ArrayList<>(events).equals(Arrays.asList("12/0","13/0","end","0/0","1/0","2/0","3/0","4/0","end")))missed++;
            events.clear();
        }
        assert missed==0:"lost M17 reply packets in "+missed+" of "+cases+" late endings";
        System.out.println("PASS "+cases+" M17 late endings with overlapping reply, duplicates, both rates and shared stream IDs");
    }
    void pairedBeforeEnd(){
        M17 second=new M17("W2XYZ",'D',"M17-M17",'C');
        int total=0,lost=0;
        for(boolean high:new boolean[]{true,false})for(int first=1;first<=3;first++)
        for(int next=first+1;next<=4;next++)for(boolean reversed:new boolean[]{true,false})
        for(int delay=0;delay<55;delay++)for(boolean terminal:new boolean[]{true,false}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);
            for(int n:new int[]{reversed?next:first,reversed?first:next}){
                M17.Frame f=m.parse(second.voice(1,n,n==next&&terminal,high,new byte[high?16:8]),54);
                s.accept(f,20);s.accept(f,20);
            }
            s.accept(mf(1,13,true),20+delay);
            s.expire(75);s.expire(130);
            List<String> expected=new ArrayList<>(Arrays.asList("12/0","13/0","end",
                first+"/0",next+"/"+(next-first-1)));
            if(!terminal){
                s.accept(m.parse(second.voice(1,next+1,true,high,new byte[high?16:8]),54),140);
                expected.add((next+1)+"/0");
            }
            expected.add("end");
            if(!new ArrayList<>(events).equals(expected))lost++;
            events.clear();total++;
        }
        for(int mode=0;mode<6;mode++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);
            s.accept(mf(2,1,mode==0),20);
            if(mode==1)s.accept(m.parse(second.voice(2,2,true,true,new byte[16]),54),30);
            else if(mode==2)s.accept(m.parse(other.voice(2,2,true,false,new byte[8]),54),30);
            else s.accept(mf(mode==3?3:2,mode==4?1:2,true),30);
            s.accept(mf(1,13,true),mode==5?75:40);
            s.expire(400);
            assert new ArrayList<>(events).equals(Arrays.asList("12/0","13/0","end")):"false pair "+mode;
            events.clear();
        }
        assert lost==0:"lost M17 paired openings "+lost+" of "+total;
        System.out.println("PASS "+total+" M17 paired openings before late final without packet zero at both rates");
    }
    void crossedSyllable(){
        M17 second=new M17("W2XYZ",'D',"M17-M17",'C');
        int cases=0,missed=0;
        for(boolean high:new boolean[]{false,true})for(boolean shared:new boolean[]{false,true})
        for(boolean reversed:new boolean[]{false,true})for(int delay=0;delay<=56;delay++)
        for(int split=0;split<=2;split++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);
            int id=shared?1:2;
            M17.Frame a=m.parse(second.voice(id,0,false,high,new byte[high?16:8]),54);
            M17.Frame b=m.parse(second.voice(id,1,true,high,new byte[high?16:8]),54);
            s.accept(reversed?b:a,30);
            if(split==0)s.accept(reversed?a:b,30);
            s.accept(mf(1,13,false),31);
            if(split==1)s.accept(reversed?a:b,31);
            s.accept(reversed?b:a,31);
            s.accept(mf(1,14,true),31+delay);
            if(split==2)s.accept(reversed?a:b,31+delay);
            s.expire(500);
            List<String> expected=new ArrayList<>(Arrays.asList("12/0","13/0","14/0","end"));
            if(delay+1<55)expected.addAll(Arrays.asList("0/0","1/0","end"));
            // A new packet zero after expiry starts fresh. The stale
            // terminal must not be replayed or close that new stream.
            else if(split==2&&reversed)expected.add("0/0");
            if(!new ArrayList<>(events).equals(expected))missed++;
            cases++;
            events.clear();
        }
        assert missed==0:missed+" incorrect M17 handoffs in "+cases+" replies overtaking the last syllable";
        // Both streams arrived in the same clock tick. A queued
        // continuation still invalidates a reply without an explicit END.
        M17Receiver.Stream active=new M17Receiver.Stream(this);
        active.accept(mf(1,12,false),0);
        active.accept(mf(2,0,false),0);
        active.accept(mf(2,1,true),0);
        active.accept(mf(1,14,false),0);
        active.expire(300);
        assert new ArrayList<>(events).equals(Arrays.asList("12/0","14/1")):events;
        events.clear();
        System.out.println("PASS "+cases+" M17 replies crossing final speech and END, both rates, duplicates and deadline");
    }
    void lateFinalGuards()throws Exception{
        for(int mode=0;mode<5;mode++){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);
            s.accept(mf(2,0,false),20);
            s.accept(mf(1,13,true),25);
            s.accept(mf(2,0,false),70);
            if(mode==0)s.accept(mf(2,1,true),75); // Deadline belongs to the first copy.
            if(mode==1)s.accept(mf(3,1,true),71);
            if(mode==2)s.accept(m.parse(other.voice(2,1,true,false,new byte[8]),54),71);
            if(mode==3){s.end(70);s.accept(mf(2,1,true),71);}
            if(mode==4)s.accept(mf(1,13,true),71);
            s.expire(500);
            expect("12/0");expect("13/0");expect("end");
            assert events.isEmpty()&&s.current==null&&s.waitMillis(500)==Long.MAX_VALUE;
        }
        System.out.println("PASS M17 overlapping reply expiry, stream, rate, disconnect and stale final isolation");
    }
    void queuedFinal()throws Exception{
        int cases=0;
        for(int delay=0;delay<55;delay++)for(int first=0;first<=4;first++)
        for(boolean early:new boolean[]{false,true})for(boolean fillFirst:new boolean[]{false,true}){
            M17Receiver.Stream s=new M17Receiver.Stream(this);
            s.accept(mf(1,12,false),0);
            M17.Frame opening=mf(2,first,first==4);
            if(early)s.accept(opening,30);
            s.accept(mf(1,14,true),30);
            if(!early)s.accept(opening,30);
            if(fillFirst)s.accept(mf(1,13,false),30+delay);
            for(int i=0;i<=4;i++)if(i!=first)s.accept(mf(2,i,i==4),30+delay);
            if(!fillFirst)s.accept(mf(1,13,false),30+delay);
            s.expire(400);
            assert new ArrayList<>(events).equals(Arrays.asList("12/0","13/0","14/0","end","0/0","1/0","2/0","3/0","4/0","end")):
                first+" "+delay+" "+early+" "+fillFirst+" "+events;
            events.clear();cases++;
        }
        System.out.println("PASS "+cases+" M17 queued final and reply overlaps with the previous caller's last speech recovered");
    }
    void bursts()throws Exception{
        for(boolean fusion:new boolean[]{true,false}){
            int mask=fusion?127:32767;
            for(int a=1;a<=4;a++)for(int b=1;b<=4;b++)for(int c=1;c<=4;c++){
                if(a==b||b==c||a==c)continue;
                for(int start:new int[]{6,mask-3,mask-2,mask-1,mask})
                    burst(fusion,start,new int[]{a,b,c,10-a-b-c});
            }
        }
        System.out.println("PASS 240 M17 and Fusion four-packet permutations with duplicates, terminal packets and wrap");
    }
    // A selector timeout can coincide with the missing packet reaching UDP.
    void queuedRepair(boolean fusion,int mode)throws Exception{
        class Wire implements ReflectorPeer{
            long now=1000;
            int waits,probes;
            public void send(byte[] b){}
            int copy(byte[] data,byte[] b){
                System.arraycopy(data,0,b,0,data.length);return data.length;
            }
            public int readFor(byte[] b,long wait){
                switch(++waits){
                    case 1:return copy(fusion?remote.poll():new byte[]{65,67,75,78},b);
                    case 2:return copy(packet(fusion,10,false),b);
                    case 3:return copy(packet(fusion,12,false),b);
                    case 4:
                        assert wait==(fusion?85:55):wait;
                        now+=mode==3?2*wait:wait;
                        return 0;
                    default:
                        assert events.size()==2+(mode==0?1:0):events;
                        active=false;return 0;
                }
            }
            public int readNow(byte[] b){
                probes++;assert probes==1:"repeated gap probe";
                if(mode==1)return -1;
                if(mode==2)return copy(new byte[]{42},b);
                return copy(packet(fusion,11,false),b);
            }
        }
        Wire wire=new Wire();
        if(fusion)new YsfReceiver(y,this,()->wire.now).run(wire);
        else new M17Receiver(m,this,()->wire.now).run(wire);
        expect("10/0");
        if(mode==0)expect("11/0");
        expect(mode==0?"12/0":"12/1");expect("end");
        assert events.isEmpty()&&wire.probes==(mode==3?0:1);
    }
    void stalledPlayout()throws Exception{
        for(boolean fusion:new boolean[]{false,true})for(boolean terminal:new boolean[]{false,true})
        for(int age:new int[]{1199,1200}){
            int first=fusion?1:0;
            if(fusion){
                var s=new YsfReceiver.Stream(this);
                s.accept(yf(Ysf.VOICE,1,"K1XYZ"),0);
                s.accept(yf(terminal?Ysf.END:Ysf.VOICE,3,"K1XYZ"),180);
                s.expire(180+age);
                s.accept(yf(Ysf.VOICE,1,"W2XYZ"),181+age);
            }else{
                var s=new M17Receiver.Stream(this);
                s.accept(mf(8,0,false),0);
                s.accept(mf(8,2,terminal),80);
                s.expire(80+age);
                s.accept(mf(9,0,false),81+age);
            }
            expect(first+"/0");
            if(age<1200&&!(fusion&&terminal))expect((first+2)+"/1");
            expect("end");expect(first+"/0");assert events.isEmpty():events;
        }
        System.out.println("PASS M17 and Fusion stalled gaps and final packets at 1199/1200 ms, clean reply");
        for(boolean fusion:new boolean[]{false,true})for(boolean opening:new boolean[]{false,true}){
            if(fusion){
                var s=new YsfReceiver.Stream(this);
                if(!opening)s.accept(yf(Ysf.VOICE,1,"K1XYZ"),0);
                int n=opening?2:3;
                s.accept(yf(Ysf.VOICE,n,"K1XYZ"),180);
                s.accept(yf(Ysf.VOICE,n+1,"K1XYZ"),200);
                s.expire(1380);
                if(!opening)expect("1/0");
                expect((n+1)+"/0");
            }else{
                var s=new M17Receiver.Stream(this);
                if(!opening)s.accept(mf(8,0,false),0);
                int n=opening?1:2;
                s.accept(mf(8,n,false),80);
                s.accept(mf(8,n+1,false),100);
                s.expire(1280);
                if(!opening)expect("0/0");
                expect((n+1)+"/0");
            }
            expect("end");assert events.isEmpty():events;
        }
        System.out.println("PASS mixed-age M17 and Fusion openings and gaps retain only fresh speech");
        for(int now:new int[]{1250,1260}){
            var m=new M17Receiver.Stream(this);
            m.accept(mf(8,0,false),0);m.accept(mf(8,2,true),40);
            m.accept(mf(9,0,false),50);m.accept(mf(9,1,false),60);
            m.expire(now);
            expect("0/0");expect("end");
            if(now==1250)expect("1/0");
            assert events.isEmpty()&&(m.current!=null)==(now==1250);
            var y=new YsfReceiver.Stream(this);
            y.accept(yf(Ysf.VOICE,1,"K1XYZ"),0);y.accept(yf(Ysf.END,3,"K1XYZ"),40);
            y.accept(yf(Ysf.VOICE,1,"W2XYZ"),50);y.accept(yf(Ysf.VOICE,2,"W2XYZ"),60);
            y.expire(now);
            expect("1/0");expect("end");
            if(now==1250)expect("2/0");
            assert events.isEmpty()&&(y.current!=null)==(now==1250);
        }
        System.out.println("PASS expired M17 and Fusion replies behind END cannot start a new call");
    }
    public static void main(String[] args)throws Exception{
        new ReflectorOrderTest().stalledPlayout();
        for(boolean fusion:new boolean[]{true,false})for(int mode=0;mode<4;mode++)
            new ReflectorOrderTest().queuedRepair(fusion,mode);
        System.out.println("PASS Fusion and M17 queued repair, empty socket, noise and stale deadline");
        new ReflectorOrderTest().fusionRekeyTail();
        new ReflectorOrderTest().announcedFusion(false);
        new ReflectorOrderTest().announcedFusion(true);
        new ReflectorOrderTest().terminalOpeningRace();
        new ReflectorOrderTest().partialOpening();
        new ReflectorOrderTest().fusionMiddleAtDeadline();
        new ReflectorOrderTest().middleAtDeadline();
        new ReflectorOrderTest().finalAtDeadline();
        new ReflectorOrderTest().crossedSyllable();
        new ReflectorOrderTest().pairedBeforeEnd();
        new ReflectorOrderTest().lateFinalGuards();
        new ReflectorOrderTest().queuedFinal();
        new ReflectorOrderTest().lateFinal();
        new ReflectorOrderTest().earlyM17();
        new ReflectorOrderTest().overtakenReply();
        new ReflectorOrderTest().shortFusion();
        new ReflectorOrderTest().fusionFinal();
        new ReflectorOrderTest().fusionFinalGuards();
        new ReflectorOrderTest().fusionGuards();
        new ReflectorOrderTest().fusionReply();
        new ReflectorOrderTest().delayedFusionEnd();
        new ReflectorOrderTest().fusionReplyDeadlines();
        new ReflectorOrderTest().partialFusionReply(Arrays.asList(args).contains("sweep"));
        new ReflectorOrderTest().fusionLateHeader();
        new ReflectorOrderTest().fusionRekey();
        new ReflectorOrderTest().missingZero();
        new ReflectorOrderTest().m17ReplyDeadlines();
        new ReflectorOrderTest().partialM17();
        new ReflectorOrderTest().partialReplyGuards();
        new ReflectorOrderTest().rapidM17();
        new ReflectorOrderTest().rapidGuards();
        new ReflectorOrderTest().shortCalls();
        new ReflectorOrderTest().deadlines();
        new ReflectorOrderTest().retired();
        new ReflectorOrderTest().bursts();
        new ReflectorOrderTest().openingAtDeadline();
        new ReflectorOrderTest().openings();
        new ReflectorOrderTest().boundaries();
        for(boolean fusion:new boolean[]{true,false})new ReflectorOrderTest().socket(fusion);
    }
}
