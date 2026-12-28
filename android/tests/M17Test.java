package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public final class M17Test {
    static final M17 sender=new M17("N0ABC",'D',"M17-M17",'C');
    static final M17 rx=new M17("K1XYZ",'D',"M17-M17",'C');
    static final byte[] speech={0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15};
    static byte[] ascii(String text){return text.getBytes(StandardCharsets.US_ASCII);}
    static byte[] hex(String s){
        byte[] b=new byte[s.length()/2];
        for(int i=0;i<b.length;i++)b[i]=(byte)Integer.parseInt(s.substring(2*i,2*i+2),16);
        return b;
    }
    static void vectors(){
        M17 echo=new M17("N0ABC",'D',"M17-M17",'A',true);
        byte[] out=echo.voice(17,0,true,true,speech);
        assert Arrays.equals(Arrays.copyOfRange(out,6,12),hex("ee6ba46df4b8"));
        assert echo.parse(out,54)==null;
        Arrays.fill(out,6,12,(byte)255);
        int sum=M17.crc(out,52);out[52]=(byte)(sum>>8);out[53]=(byte)sum;
        assert echo.parse(out,54).caller.equals("N0ABC");
        assert sender.parse(out,54)==null;
        assert new M17("W1XYZ",'D',"M17-M17",'A',true).parse(out,54)==null;
        System.out.println("PASS M17 #PARROT address, broadcast reply, own identity and ordinary module isolation");
        assert M17.address("AB1CD")==0x9fdd51;
        assert M17.crc(ascii("123456789"),9)==0x772b;
        assert M17.label(0).isEmpty()&&M17.label(M17.ALL).isEmpty();
        for(String s:new String[]{"A","M17-M17 C","AB1CD   D",".........","N0ABC/P","K1XYZ-1"})
            assert M17.label(M17.address(s)).equals(s);
        assert Arrays.equals(sender.connect(),hex("434f4e4e17d784772e8643"));
        byte[] expected=hex("4d31372012341202bccecaed17d784772e8600050000000000000000000000000000ffff000102030405060708090a0b0c0d0e0fe2a1");
        assert Arrays.equals(expected,sender.voice(0x1234,32767,true,true,speech));
        var f=rx.parse(expected,54);
        assert f.caller.equals("N0ABC")&&f.last&&f.sequence==32767&&f.stream==0x1234&&f.high;
        assert Arrays.equals(speech,f.speech)&&sender.parse(expected,54)==null;
        for(int i=0;i<54;i++){
            assert rx.parse(expected,i)==null;
            for(int bit=1;bit<256;bit*=2){
                expected[i]^=bit;assert rx.parse(expected,54)==null;expected[i]^=bit;
            }
        }
        assert rx.parse(Arrays.copyOf(expected,55),55)==null;
        assert new M17("K1XYZ",'D',"M17-M17",'A').parse(expected,54)==null;
        for(int type=0;type<32;type++){
            expected[19]=(byte)type;
            int crc=M17.crc(expected,52);expected[52]=(byte)(crc>>8);expected[53]=(byte)crc;
            assert (rx.parse(expected,54)!=null)==(type==5||type==7);
        }
        byte[] low=sender.voice(7,3,false,false,Arrays.copyOf(speech,8));
        Arrays.fill(low,44,52,(byte)127);
        int crc=M17.crc(low,52);low[52]=(byte)(crc>>8);low[53]=(byte)crc;
        assert Arrays.equals(rx.parse(low,54).speech,Arrays.copyOf(speech,8));
        System.out.println("PASS M17 base-40, CRC, 432 bit errors, module isolation and both voice layouts");
    }
    static final class Sink implements M17Receiver.Sink {
        volatile boolean running=true;
        int links,ends;
        final List<Integer> gaps=new ArrayList<>();
        public boolean running(){return running;}
        public void linked(){links++;}
        public void frame(M17.Frame f,int missing){assert f.caller.equals("N0ABC");gaps.add(missing);}
        public void end(){ends++;}
    }
    static byte[] voice(int stream,int n,boolean last){return sender.voice(stream,n,last,true,speech);}
    static M17.Frame frame(int stream,int n,boolean last){return rx.parse(voice(stream,n,last),54);}
    static void streams(){
        Sink sink=new Sink();
        var s=new M17Receiver.Stream(sink);
        s.accept(frame(1,32766,false),0);s.accept(frame(1,32766,false),20);
        s.accept(frame(1,0,false),80);s.accept(frame(1,32767,false),90);
        s.accept(frame(2,1,false),100);s.accept(frame(1,1,true),120);
        s.accept(frame(1,0,false),160);s.accept(frame(2,4,true),180);
        s.accept(frame(2,5,false),200);s.expire(1199);assert sink.ends==1;
        s.expire(1200);assert sink.ends==2;
        assert sink.gaps.equals(Arrays.asList(0,0,0,0,0));
        s.accept(frame(3,17,false),2000);
        s.accept(frame(4,0,false),2040); // overlapping stream is ignored
        assert sink.ends==2;
        s.accept(frame(5,0,false),2240);
        assert sink.ends==3&&s.current.stream==5;
        s.accept(frame(3,18,true),2280); // late final from previous station
        assert sink.ends==3&&s.current.stream==5;
        s.accept(frame(5,1,true),2320);
        assert sink.ends==4&&s.current==null&&sink.gaps.size()==8;
        System.out.println("PASS M17 lost end marker, fresh caller, overlap and retired stream suppression");
    }
    static void send(DatagramSocket s,byte[] b)throws IOException{s.send(new DatagramPacket(b,b.length));}
    static byte[] read(DatagramSocket s)throws IOException{
        DatagramPacket p=new DatagramPacket(new byte[128],128);
        s.receive(p);return Arrays.copyOf(p.getData(),p.getLength());
    }
    static void loop(boolean reject)throws Exception{
        InetAddress loop=InetAddress.getLoopbackAddress();
        try(DatagramSocket server=new DatagramSocket(0,loop);DatagramSocket client=new DatagramSocket(0,loop)){
            server.connect(loop,client.getLocalPort());client.connect(loop,server.getLocalPort());
            server.setSoTimeout(3000);
            Sink sink=new Sink();
            FutureTask<String> task=new FutureTask<>(()->{
                try{new M17Receiver(rx,sink).run(new TestPeer(client));return "";}
                catch(IOException e){return e.getMessage();}
            });
            Thread worker=new Thread(task);worker.setDaemon(true);worker.start();
            assert Arrays.equals(read(server),rx.connect());
            send(server,voice(7,0,false));send(server,ascii("ACKNX"));
            if(reject){
                send(server,ascii("NACK"));
                assert task.get(3,TimeUnit.SECONDS).contains("declined");
                assert sink.links==0&&sink.gaps.isEmpty();return;
            }
            send(server,ascii("ACKN"));send(server,ascii("ACKN"));
            send(server,Arrays.copyOf(voice(1,1,false),55));
            send(server,voice(2,0,false));send(server,voice(2,1,true));
            send(server,ascii("PING123456"));
            assert Arrays.equals(read(server),rx.pong());
            sink.running=false;send(server,ascii("wake"));
            assert Arrays.equals(read(server),rx.disconnect());
            assert task.get(3,TimeUnit.SECONDS).isEmpty();
            assert sink.links==1&&sink.ends==1&&sink.gaps.equals(Arrays.asList(0,0));
        }
    }
    // Drive the actual receiver without a network or real-time sleeps.
    static void quietLink(boolean fresh,int endSequence)throws Exception{
        Sink sink=new Sink();
        class Quiet implements ReflectorPeer {
            long now;
            int reads,sent,pings,ends;
            public void send(byte[] data){
                if(Arrays.equals(data,rx.pong())){pings++;return;}
                assert Arrays.equals(data,sent==0?rx.connect():rx.disconnect());
                sent++;
            }
            public int readFor(byte[] data,long wait){
                reads++;
                assert wait>0&&reads<80:"unexpected polling "+wait;
                byte[] packet;
                if(reads==1)packet=ascii("ACKN");
                else if(pings<60){
                    // Ten quiet minutes. No timer polls between PINGs.
                    assert wait==30000:wait;
                    now+=10000;packet=ascii("PING123456");
                }else{
                    // A delayed END on an otherwise silent channel is not
                    // a heartbeat. A genuine speaker just before expiry is.
                    long next=600000+(ends<5?(ends+1)*5000L:29990);
                    if(ends==6||now+wait<next){now+=wait;return 0;}
                    now=next;ends++;
                    packet=fresh&&ends==6?voice(2,1,false):voice(1,endSequence,true);
                }
                System.arraycopy(packet,0,data,0,packet.length);return packet.length;
            }
        }
        Quiet wire=new Quiet();
        try{new M17Receiver(rx,sink,()->wire.now).run(wire);throw new AssertionError();}
        catch(IOException expected){assert "M17 connection timed out".equals(expected.getMessage());}
        assert wire.now==600000+(fresh?59990:30000):"link expired at "+wire.now;
        assert wire.sent==2&&wire.pings==60&&sink.links==1;
        assert sink.gaps.size()==(fresh?1:0)&&sink.ends==sink.gaps.size();
    }
    public static void main(String[] args)throws Exception{
        for(int end:new int[]{1,23}){quietLink(false,end);quietLink(true,end);}
        System.out.println("PASS ten quiet M17 minutes, orphan END expiry and last-moment speech");
        vectors();streams();loop(true);loop(false);
        System.out.println("PASS M17 loopback link, rejection, keepalive, wrap, gaps, expiry and disconnect");
    }
}
