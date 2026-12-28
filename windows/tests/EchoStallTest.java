package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import static local.relay.voice.EchoPeerTest.*;

final class EchoStallTest {
    static void queuedAge()throws Exception{
        for(String release:List.of("timer","repair","bye"))for(int age:new int[]{1199,1200}){
            var delivered=new ArrayList<Long>();
            var fixture=new Fixture(){
                public void packetAt(short[] samples,int missing,long arrived){delivered.add(arrived);}
            };
            try(var peer=fixture.peer){
                peer.start(900);
                peer.receive(true,hello,hello.length,901);
                peer.receive(false,voice(1),144,2090,990);
                peer.receive(false,voice(3),144,2100,1000);
                assert delivered.equals(List.of(990L));
                long now=1000L+age;
                switch(release){
                    case "timer"->peer.tick(now);
                    case "repair"->peer.receive(false,voice(2),144,now,now);
                    case "bye"->peer.receive(true,bye,bye.length,now);
                }
                var expected=new ArrayList<>(List.of(990L));
                if(release.equals("repair"))expected.add(now);
                if(age<1200)expected.add(1000L);
                assert delivered.equals(expected):release+" "+age+" "+delivered;
            }
        }
        System.out.println("PASS EchoLink transport age at 1199/1200 ms through timer, repair and BYE");
    }
    static void direct(boolean goodbye)throws Exception{
        var ip=InetAddress.getByName("127.0.0.1");
        try(var audio=new DatagramSocket(0,ip);var control=new DatagramSocket(0,ip)){
            var f=new Fixture();
            var wire=new EchoDirect(ip,ip,0,0,audio.getLocalPort(),control.getLocalPort());
            try(var p=new EchoPeer(wire,f,ME,"Local",REMOTE)){
                p.start(1000);
                var request=read(control);
                reply(control,request,hello);
                wire.poll(p,()->1000);
                var info=stationInfo(audio);
                reply(audio,info,voice(1));
                wire.poll(p,()->1010);
                assert f.speech.isEmpty()&&p.deadline()==1050;
                if(!goodbye){
                    reply(audio,info,voice(2));
                    wire.poll(p,()->2510);
                    p.tick(2560);
                    assert f.speech.size()==1;
                    try(var gsm=new GsmVoice()){
                        assert Arrays.equals(f.speech.getFirst(),gsm.decode(EchoVoice.parse(voice(2),144).payload));
                    }
                }
                reply(control,request,bye);
                wire.poll(p,()->2580);
                assert p.state()==EchoPeer.State.LEFT&&f.speech.size()==(goodbye?0:1);
            }
        }
    }
    // Separate socket fills with a deterministic pause after the first fragment.
    static final class Fragments extends Socket {
        long time=1000;
        final ArrayDeque<byte[]> chunks=new ArrayDeque<>();
        final InputStream input=new InputStream(){
            public int read(){throw new AssertionError();}
            public int read(byte[] data,int off,int len)throws IOException{
                var chunk=chunks.remove();
                if(chunk.length==0){time+=1500;throw new SocketTimeoutException();}
                assert len>=chunk.length;
                System.arraycopy(chunk,0,data,off,chunk.length);
                return chunk.length;
            }
        };
        public InputStream getInputStream(){return input;}
        public OutputStream getOutputStream(){return OutputStream.nullOutputStream();}
        public void setTcpNoDelay(boolean enabled){}
        public void setSoTimeout(int ms){}
    }
    static void proxy(int split)throws Exception{
        var ip=(Inet4Address)InetAddress.getByName("192.0.2.4");
        var socket=new Fragments();var f=new Fixture();
        var old=EchoProxyFrame.pack(5,ip,voice(7));
        var fresh=EchoProxyFrame.pack(5,ip,voice(8));
        var online=EchoProxyFrame.pack(6,ip,hello);
        socket.chunks.add("12345678".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        socket.chunks.add(online);
        socket.chunks.add(Arrays.copyOf(old,split));
        socket.chunks.add(new byte[0]);
        socket.chunks.add(Arrays.copyOfRange(old,split,old.length));
        socket.chunks.add(online);socket.chunks.add(fresh);
        socket.chunks.add(EchoProxyFrame.pack(6,ip,bye));
        try(var wire=new EchoProxy(socket,ME,new byte[]{65},ignored->{},()->socket.time);
            var p=new EchoPeer(wire.borrowMedia(),f,ME,"Local",REMOTE)){
            wire.select(ip);p.start(socket.time);
            wire.poll(p);wire.poll(p);wire.poll(p);
            assert f.online==1&&f.speech.isEmpty()&&socket.time==2500;
            wire.poll(p);assert f.hearts==2;
            wire.poll(p);wire.poll(p);
            assert p.state()==EchoPeer.State.LEFT&&f.speech.size()==1;
            try(var gsm=new GsmVoice()){
                assert Arrays.equals(f.speech.getFirst(),gsm.decode(EchoVoice.parse(voice(8),144).payload));
            }
        }
    }
    public static void main(String[] args)throws Exception{
        queuedAge();
        assert !EchoPeer.stale(2199,1000)&&EchoPeer.stale(2200,1000);
        direct(true);direct(false);
        for(int split=1;split<153;split++)proxy(split);
        System.out.println("PASS 1.5 s stalls on Direct UDP and 152 split proxy records, fresh GSM, heartbeat and BYE");
    }
}
