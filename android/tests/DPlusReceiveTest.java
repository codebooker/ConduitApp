package local.relay.voice;
import java.util.*;

/** Feed the shared REF / XRF decoder directly. No sockets or audio device. */
public final class DPlusReceiveTest implements Master.Listener {
    final List<String> events=new ArrayList<>();
    final Master m=new Master("N0ABC","REF001",'C',"127.0.0.1",0,this);
    public boolean listenOnly(){return true;}
    public void online(){throw new AssertionError();}
    public void failed(String error){throw new AssertionError();}
    public void station(String name){events.add(name);}
    int missing;
    public void audio(int source,byte[] data,int skipped){missing+=skipped;audio(source,data);}
    public void audio(int source,byte[] data){events.add((data==null?"end":"frame")+source);}
    static byte[] packet(int length,int type,int id,int sequence){
        byte[] frame=new byte[length];
        frame[6]=(byte)type;frame[15]=(byte)id;frame[16]=(byte)sequence;
        return frame;
    }
    static byte[] header(int id,String caller){
        byte[] frame=packet(58,16,id,0);
        DPlus.put(frame,20,"REF001 C");DPlus.put(frame,44,caller);
        return frame;
    }
    void check(){
        assert m.listenOnly;
        DPlus d=m.star;
        for(int size=0;size<=64;size++){
            byte[] raw=new byte[size];
            if(size>6)raw[6]=16;
            assert DPlus.frameShape(raw)==(size==58);
            if(size>6)raw[6]=32;
            assert DPlus.frameShape(raw)==(size==29||size==32);
            if(size>6)raw[6]=0;
            d.receive(raw);
        }
        assert events.isEmpty();
        assert d.deadline(4000,30000)==4000;
        assert d.deadline(3000,17)==17;
        d.receive(header(1,"W1ABC"),1000);
        assert d.deadline(3000,16000)==2200;
        assert d.deadline(1900,30000)==1900;
        assert d.deadline(4000,1800)==1800;
        d.expire(2199);
        assert d.deadline(3000,16000)==2200;
        d.receive(packet(29,32,1,20),2199);
        d.receive(packet(58,32,1,0),2200);
        assert events.equals(List.of("W1ABC","frame1")):events;
        d.receive(packet(58,32,1,64),2200);
        d.receive(packet(29,32,1,0),2200);
        d.receive(packet(29,32,1,0),2200);
        assert events.equals(List.of("W1ABC","frame1","frame1")):events;
        d.receive(header(2,"W1ABC"),2200);
        d.receive(packet(32,32,1,64),2200);
        d.receive(packet(29,32,2,1),2200);
        d.receive(header(3,"K2ABC"),2220);
        d.receive(packet(29,32,3,0),2220);
        d.receive(packet(32,32,3,64),2240);
        assert d.deadline(3000,16000)==3000;
        System.out.println("PASS REF and XRF idle poll reduction, keepalive deadlines, active timer and idle restoration");
        assert events.equals(List.of("W1ABC","frame1","frame1","frame2","end2","K2ABC","frame3","end3")):events;
    }
    void overlap(){
        DPlus d=m.star;
        for(String caller:new String[]{"","        ","N0ABC"}){
            events.clear();missing=0;
            d.receive(header(7,"W1ABC"),1000);
            d.receive(packet(29,32,7,20),1020);
            d.receive(header(8,caller),1500);
            d.receive(packet(29,32,8,0),1510);
            d.receive(packet(32,32,8,64),1520);
            assert d.deadline(9000,9000)==2220:events;
            d.receive(packet(29,32,7,0),2219);
            d.receive(packet(32,32,7,64),2220);
            assert events.equals(List.of("W1ABC","frame7","frame7","end7"))&&missing==0:events;
        }
        // The selector can return its next datagram right on the deadline.
        events.clear();
        d.receive(header(9,"W1ABC"),3000);
        d.receive(packet(29,32,9,0),3010);
        d.receive(packet(29,32,9,1),4210);
        assert events.equals(List.of("W1ABC","frame9","end9")):events;
        d.receive(header(9,"W1ABC"),4220);
        d.receive(packet(29,32,9,0),4230);
        d.receive(header(9,"W1ABC"),5430);
        assert m.bufferedOpeningMillis(5430)==1200;
        d.receive(packet(29,32,9,0),5440);
        d.receive(packet(32,32,9,64),5450);
        assert events.size()==9:events;
        for(int i=0;i<9;i+=3)assert events.subList(i,i+3).equals(List.of("W1ABC","frame9","end9")):events;
        System.out.println("PASS D-STAR unrelated headers, late voice, timeout and reused stream ID");
    }
    void lateBurst(){
        DPlus d=m.star;
        d.receive(header(5,"K1ABC"),1000);
        for(int n:new int[]{18,19,20,0,1,2,20,0,1,2,3})d.receive(packet(29,32,5,n),1010);
        assert Collections.frequency(events,"frame5")==7:"stale frames played again "+events;
    }
    void gaps(){
        for(int first=0;first<21;first++){
            for(int step=1;step<=21;step++){
                DPlus d=m.star;
                events.clear();missing=0;
                d.receive(header(7,"K1ABC"),1000);
                d.receive(packet(29,32,7,first),1000);
                int n=(first+step)%21;
                if(step>10){
                    d.receive(packet(29,32,7,n),1020);
                    assert events.size()==2:"rewound "+first+" "+step;
                }
                long arrived=1000+20*step;
                d.receive(header(7,"K1ABC"),arrived-1);
                d.receive(packet(29,32,7,n),arrived);
                d.receive(packet(29,32,7,n),arrived+1);
                d.receive(packet(29,32,7,(n+1)%21),arrived+20);
                d.receive(packet(32,32,7,64),arrived+40);
                assert missing==step-1:first+" "+step+" skipped "+missing;
                assert events.equals(List.of("K1ABC","frame7","frame7","frame7","end7")):first+" "+step+" "+events;
            }
        }
        System.out.println("PASS D-STAR late bursts and 441 rollover, gap and header refresh cases");
    }
    public static void main(String[] args){
        new DPlusReceiveTest().overlap();
        new DPlusReceiveTest().gaps();
        new DPlusReceiveTest().lateBurst();
        new DPlusReceiveTest().check();
        System.out.println("PASS D-STAR frame shape, duplicate rejection, stream refresh, late terminator and new caller");
    }
}
