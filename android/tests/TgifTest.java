package local.relay.voice;
import java.net.*;
import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.security.*;

public class TgifTest implements Master.Listener {
    final BlockingQueue<String> results=new LinkedBlockingQueue<>();
    public boolean listenOnly(){return true;}
    public void online(){results.add("online");}
    public void failed(String reason){results.add("failed");}
    public void audio(int src,byte[] b){
        if(b!=null){
            assert b.length==27;
            for(int i=0;i<27;i++)assert (b[i]&255)==160+i;
        }
        results.add(src+(b==null?" end":" audio"));
    }
    DatagramSocket socket;
    SocketAddress peer;
    int id=123456701;
    void expect(String s)throws Exception{assert s.equals(results.poll(2,TimeUnit.SECONDS)):s;}
    byte[] read(String tag,int size)throws Exception{
        DatagramPacket p=new DatagramPacket(new byte[500],500);
        socket.receive(p);peer=p.getSocketAddress();
        assert p.getLength()==size&&new String(p.getData(),0,tag.length()).equals(tag);
        assert ByteBuffer.wrap(p.getData()).getInt(tag.length())==id;
        return Arrays.copyOfRange(p.getData(),tag.length()+4,size);
    }
    void send(byte[] b)throws Exception{socket.send(new DatagramPacket(b,b.length,peer));}
    void confirmLogin()throws Exception{
        read("RPTPING",11);
        send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(id).array());
    }
    void ack(int n)throws Exception{send(ByteBuffer.allocate(10).put("RPTACK".getBytes()).putInt(n).array());}
    void frame(int tg,int seq,int flags)throws Exception{frame(tg,seq,flags,47);}
    void frame(int tg,int seq,int flags,int stream)throws Exception{
        byte[] b=new byte[55];
        ByteBuffer.wrap(b).put("DMRD".getBytes()).putInt(2345678).position(7).putInt(tg).putInt(id).put((byte)flags).putInt(stream);
        b[7]=(byte)2345678;b[4]=(byte)seq;
        for(int i=0;i<13;i++){b[20+i]=(byte)(160+i);b[40+i]=(byte)(174+i);}
        b[33]=(byte)0xa0;b[39]=13;send(b);
    }
    // Verify the real worker releases its transport after sending logout.
    // RecoveryTest uses a simulated clock for the actual retry deadlines.
    void rejoin(Destination.Network network)throws Exception{
        try(DatagramSocket s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            socket=s;s.setSoTimeout(2500);
            for(int pass=0;pass<2;pass++){
                Master m=new Master("W1ABC",id,"127.0.0.1",s.getLocalPort(),
                    network.group(91),"sample".getBytes(),this);
                m.start();
                try{
                    read("RPTL",8);ack(0x01020304);read("RPTK",40);ack(id);
                    read("RPTC",302);ack(id);confirmLogin();expect("online");
                    assert m.listenOnly&&m.loginTransport()!=null;
                    frame(91,1,16);expect("2345678 audio");
                    SocketAddress active=peer;
                    m.disconnect();read("RPTCL",9);assert active.equals(peer);
                }finally{m.disconnect();m.join(1500);}
                assert !m.isAlive()&&!m.connected&&m.loginTransport()==null;
                assert Arrays.equals(m.key,new byte[6]);
                if(!results.isEmpty())expect("2345678 end");
                assert results.isEmpty();
            }
        }
        System.out.println("PASS "+network+" loopback receive, logout, socket cleanup and rejoin");
    }
    void run()throws Exception{
        int a=Destination.TGIF+91,b=Destination.TGIF+3100;
        assert !Destination.direct(a)&&Destination.valid(a)&&!Destination.valid(Destination.TGIF);
        assert Destination.reconnect(a,91)&&Destination.reconnect(-103,b)&&!Destination.reconnect(a,b);
        assert !Destination.target(91).equals(Destination.target(a));
        var list=Arrays.asList(new Directory.Item(91,"One"),new Directory.Item(a,"Two"));
        assert Directory.find(list,"TGIF").size()==1&&Directory.find(list,"brandmeister").size()==1;
        assert Directory.find(list,"91").size()==2;
        try(DatagramSocket s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            socket=s;s.setSoTimeout(2500);
            Master m=new Master("W1ABC",id,"127.0.0.1",s.getLocalPort(),a,"sample".getBytes(),this);
            assert m.listenOnly&&Tgif.status(a).endsWith("Local filter 91");
            m.start();read("RPTL",8);frame(91,0,16);ack(0x01020304);
            assert Arrays.equals(read("RPTK",40),MessageDigest.getInstance("SHA-256").digest(new byte[]{1,2,3,4,115,97,109,112,108,101}));
            ack(id+1);assert !m.connected;ack(id);assert new String(read("RPTC",302)).startsWith("W1ABC   ");
            assert !m.connected;ack(id);confirmLogin();expect("online");
            assert !m.unlockGroup(a,60,false)&&!m.reserve()&&!m.tune(91);
            frame(3100,1,16);frame(91,2,64);frame(91,255,144);frame(91,255,144);frame(91,254,144);frame(91,0,1);frame(91,0,129);
            expect("2345678 audio");expect("2345678 audio");
            assert m.tune(b);expect("2345678 end");expect("online");
            frame(91,1,16);frame(3100,2,16);frame(3100,3,34);
            expect("2345678 audio");expect("2345678 end");
            // Return before delayed packets from the first visit have drained.
            assert m.tune(a);expect("online");
            frame(91,1,129,47);
            frame(91,2,162,47);
            assert results.poll(100,TimeUnit.MILLISECONDS)==null:"Stale first-group audio";
            frame(91,254,16,100);
            frame(91,255,2,101); // wrong stream
            frame(91,255,162,100); // wrong timeslot cannot terminate
            frame(91,1,3,100); // lost 255 and 0, accept next valid sequence
            frame(91,0,34,100); // out-of-order terminator
            frame(91,2,4,100);
            frame(91,3,34,100);
            expect("2345678 audio");expect("2345678 audio");expect("2345678 audio");expect("2345678 end");
            assert m.tune(b);expect("online");
            frame(3100,2,16); // late arrival after end
            frame(3100,3,34);
            frame(3100,0,16,49); // next transmission has a different stream
            frame(3100,2,2,49); // missing first burst after sync
            expect("2345678 audio");expect("2345678 audio");expect("2345678 end");
            // The previous stream ended through idle timeout, even without a terminator.
            assert results.isEmpty();
            s.setSoTimeout(6200);long before=m.lastAck;
            read("RPTPING",11);
            send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(id+1).array());
            send("MSTPONG".getBytes());
            send(ByteBuffer.allocate(12).put("MSTPONG".getBytes()).putInt(id).array());
            Thread.sleep(80);assert m.lastAck==before;
            send(ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(id).array());
            for(int i=0;i<80&&m.lastAck==before;i++)Thread.sleep(10);
            assert m.lastAck>before;
            m.disconnect();read("RPTCL",9);m.join(1200);assert !m.isAlive();
            Master reject=new Master("W1ABC",id,"127.0.0.1",s.getLocalPort(),a,"test".getBytes(),this);
            reject.start();read("RPTL",8);send("MSTNAK".getBytes());expect("failed");reject.join(1000);
            assert !reject.isAlive()&&!reject.connected&&Arrays.equals(reject.key,new byte[4]);
        }
        System.out.println("PASS TGIF rapid filter return, stream and slot isolation, sequence wrap, lost bursts and invalid pongs");
        System.out.println("PASS TGIF loopback authentication, rejection, RX unpack, local switch, late packets, idle closure, keepalive and TX lock");
    }
    // ART only. Return the actual native sender's datagrams through the UDP worker.
    static final class EchoPeer extends TgifTest {
        public boolean listenOnly(){return false;}
        public void audio(int src,byte[] data){results.add(src+" "+Arrays.toString(data));}
        void check(int group,boolean echo)throws Exception{
            int selected=Destination.Network.TGIF_NET.group(group);
            try(DatagramSocket s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
                socket=s;s.setSoTimeout(2500);
                Master m=new Master("W1ABC",id,"127.0.0.1",s.getLocalPort(),selected,"sample".getBytes(),this);
                m.start();
                try{
                    read("RPTL",8);ack(0x01020304);read("RPTK",40);ack(id);
                    read("RPTC",302);ack(id);confirmLogin();expect("online");
                    assert m.unlockGroup(selected,60,true)&&m.reserve();
                    Press press=new Press(m,()->true,60);
                    byte[][] speech=new byte[8][27];
                    for(int i=0;i<speech.length;i++){
                        for(int j=0;j<27;j++)speech[i][j]=(byte)(31*i+j);
                        if(i==speech.length-1)m.writeTail(speech[i]);
                        else assert press.put(speech[i]);
                    }
                    byte[][] frames=new byte[speech.length+2][];
                    int stream=0;
                    for(int i=0;i<frames.length;i++){
                        DatagramPacket p=new DatagramPacket(new byte[64],64);
                        s.receive(p);
                        assert peer.equals(p.getSocketAddress())&&p.getLength()==55;
                        byte[] b=frames[i]=Arrays.copyOf(p.getData(),55);
                        ByteBuffer buf=ByteBuffer.wrap(b);
                        assert new String(b,0,4).equals("DMRD")&&(b[4]&255)==i;
                        assert (buf.getInt(4)&0xffffff)==m.id&&(buf.getInt(7)&0xffffff)==group;
                        assert buf.getInt(11)==id;
                        int phase=(i-1)%6;
                        int type=i==0?33:i==frames.length-1?34:phase==0?16:phase;
                        assert (b[15]&255)==(128|type);
                        if(i==0)stream=buf.getInt(16);
                        assert stream!=0&&buf.getInt(16)==stream;
                    }
                    synchronized(m){
                        assert m.transmitting();
                        for(byte[] b:frames)m.tgif.parse(b);
                        assert results.isEmpty()&&!m.occupied();
                        m.endCall();m.releaseGroup();
                    }
                    assert !m.transmitting();
                    for(byte[] b:frames){
                        byte[] other=b.clone();other[10]^=1;send(other);
                        byte[] priv=b.clone();priv[15]|=64;send(priv);
                    }
                    for(byte[] b:frames)send(b);
                    if(echo){
                        for(byte[] data:speech)expect(m.id+" "+Arrays.toString(data));
                        expect(m.id+" null");
                        for(byte[] b:frames)send(b);
                    }
                    // A different caller marks the end of the rejected packets.
                    frame(group,1,144,47);frame(group,2,162,47);
                    byte[] next=new byte[27];
                    for(int i=0;i<27;i++)next[i]=(byte)(160+i);
                    expect("2345678 "+Arrays.toString(next));expect("2345678 null");
                    m.disconnect();read("RPTCL",9);
                }finally{m.disconnect();m.join(1500);}
                assert !m.isAlive()&&results.isEmpty();
            }
            System.out.println("PASS TGIF "+group+" native group TX, own echo "+(echo?"accepted":"filtered")+" and next caller");
        }
    }
    public static void main(String[] args)throws Exception{
        if(args.length==1&&args[0].equals("parrot")){
            new EchoPeer().check(9990,true);
            new EchoPeer().check(31000,true);
            new EchoPeer().check(91,false);
            return;
        }
        for(Destination.Network n:Destination.Network.values()){
            assert Tgif.echoGroup(n.group(9990))==(n==Destination.Network.TGIF_NET||n==Destination.Network.SYSTEM_X);
            assert !Tgif.echoGroup(n.group(91));
            if(n!=Destination.Network.BM)new TgifTest().rejoin(n);
        }
        new TgifTest().run();
    }
}
