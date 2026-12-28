package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;

final class P25ReceiverTest implements P25Receiver.Sink {
    final P25 radio=new P25("N0ABC",1234567,12345);
    final P25 remote=new P25("N1XYZ",7654321,12345);
    long now;
    int starts,beats,ends,blocks,offline;
    boolean running=true;
    final List<Integer> words=new ArrayList<>();
    public boolean running(){return running;}
    public void linked(){starts++;}
    public void heartbeat(){beats++;}
    public void offline(){offline++;}
    public void activity(){assert starts==1;}
    public void audio(int id,byte[] speech){
        assert id==remote.source;
        if(speech==null)ends++;else{blocks++;words.add(speech.length==0?-1:(int)speech[0]);}
    }
    final class Wire extends DatagramSocket {
        int timeout,polls,unlinks;
        Queue<byte[]> incoming=new ArrayDeque<>();
        Wire()throws SocketException{super((SocketAddress)null);}
        public boolean isConnected(){return true;}
        public void setSoTimeout(int ms){timeout=ms;}
        public void send(DatagramPacket p){
            assert p.getAddress()==null&&!isBound();
            if(Arrays.equals(p.getData(),radio.poll()))polls++;
            else{assert Arrays.equals(p.getData(),radio.unlink());unlinks++;}
        }
        public void receive(DatagramPacket p)throws IOException{
            if(incoming.isEmpty()){now+=timeout;throw new SocketTimeoutException();}
            byte[] bytes=incoming.remove();
            if(bytes.length==0){running=false;return;}
            assert p.getLength()==23;
            System.arraycopy(bytes,0,p.getData(),0,bytes.length);
            p.setLength(bytes.length);
        }
    }
    void run(int mode)throws Exception{
        try(Wire w=new Wire()){
            w.incoming.add(radio.unlink());
            w.incoming.add(Arrays.copyOf(radio.poll(),12));
            for(int i=0;i<18;i++)w.incoming.add(remote.packet(i,new byte[11]));
            if(mode!=0){
                w.incoming.add(radio.poll());
                w.incoming.add(radio.poll());
                for(int i=0;i<18;i++)w.incoming.add(remote.packet(i,new byte[11]));
                if(mode==2)w.incoming.add(new byte[0]);
            }
            try{new P25Receiver(radio,this,()->now).run(new TestPeer(w));assert mode==2;}
            catch(IOException e){assert mode!=2&&e.getMessage().contains(mode==0?"did not respond":"timed out");}
            assert offline==1;
            assert starts==(mode==0?0:1)&&beats==starts&&blocks==starts*18&&ends==starts;
            assert w.unlinks==starts&&w.polls==(mode==0?3:mode==1?6:1):w.polls;
        }
    }
    // A delayed selector can wake with a whole pair of voice bursts
    // ahead of the heartbeat. Only a real poll may renew the session.
    void queued(int count,boolean repeated,boolean ack)throws Exception{
        class Delayed implements ReflectorPeer {
            int waits,reads,polls,unlinks;
            public void send(byte[] data){
                if(Arrays.equals(data,radio.poll()))polls++;
                else{assert Arrays.equals(data,radio.unlink());unlinks++;}
            }
            int copy(byte[] packet,byte[] b){
                System.arraycopy(packet,0,b,0,packet.length);
                return packet.length;
            }
            public int readFor(byte[] b,long ms){
                if(++waits==1)return copy(remote.poll(),b);
                if(waits==2){now=30000;return 0;}
                assert ack&&!repeated&&waits==3&&ms>0&&ms<=5000;
                running=false;return 0;
            }
            public int readNow(byte[] b){
                reads++;assert reads<=26;
                if(reads<=count)return copy(remote.packet(repeated?0:reads-1,new byte[11]),b);
                if(ack)return copy(remote.poll(),b);
                return -1;
            }
        }
        Delayed peer=new Delayed();
        boolean resume=ack&&!repeated;
        try{
            new P25Receiver(radio,this,()->now).run(peer);
            assert resume;
        }catch(IOException e){
            if(resume||!e.getMessage().equals("P25 connection timed out"))throw e;
        }
        assert starts==1&&beats==(resume?1:0)&&offline==1&&peer.unlinks==1;
        assert peer.waits==(resume?3:2)&&peer.polls==(resume?2:1);
        assert peer.reads==(repeated?9:count+1):peer.reads;
        if(count==18&&!repeated)assert blocks==18&&ends==1:blocks;
    }
    void queuedUdp()throws Exception{
        InetAddress host=InetAddress.getLoopbackAddress();
        try(DatagramSocket server=new DatagramSocket(0,host);
            SessionSocket client=new SessionSocket(host,server.getLocalPort())){
            server.setSoTimeout(1500);
            class Peer implements ReflectorPeer {
                int waits,reads;
                public void send(byte[] b)throws IOException{client.send(b);}
                void queue(byte[] b)throws IOException{server.send(new DatagramPacket(b,b.length));}
                public int readFor(byte[] b,long ms)throws IOException{
                    DatagramPacket p=new DatagramPacket(new byte[24],24);
                    // The second wait immediately follows the link reply.
                    if(waits!=1){
                        server.receive(p);
                        assert Arrays.equals(Arrays.copyOf(p.getData(),p.getLength()),radio.poll());
                    }
                    if(++waits==1){
                        server.connect(p.getSocketAddress());
                        queue(remote.poll());
                        return client.readFor(b,1500);
                    }
                    if(waits==4){running=false;return 0;}
                    assert waits<=3;
                    for(int i=0;i<7;i++)queue(new byte[]{1});
                    for(int i=0;i<18;i++)queue(remote.packet(i,new byte[11]));
                    queue(remote.poll());
                    now+=30000;
                    return 0;
                }
                public int readNow(byte[] b)throws IOException{
                    reads++;
                    return client.readNow(b);
                }
            }
            Peer peer=new Peer();
            new P25Receiver(radio,this,()->now).run(peer);
            assert peer.reads==52&&starts==1&&beats==2&&blocks==36&&offline==1;
        }
    }
    enum Arrival { DIRECT, QUEUED, AFTER_POLL, EMPTY, NOISE, POLL }
    void deadlineWord(int missing,int late,Arrival arrival,boolean wrongGroup)throws Exception{
        boolean queued=arrival!=Arrival.DIRECT;
        class Peer implements ReflectorPeer{
            int next=-1,reads;
            boolean timeout,returned;
            public void send(byte[] b){}
            int word(byte[] b,int slot){
                byte[] voice=new byte[11];voice[0]=(byte)slot;
                byte[] data=remote.packet(slot,voice);
                if(slot==3&&wrongGroup)data[3]^=1;
                System.arraycopy(data,0,b,0,data.length);return data.length;
            }
            public int readNow(byte[] b){
                reads++;assert timeout&&queued&&reads==1;
                if(arrival==Arrival.EMPTY)return -1;
                if(arrival==Arrival.NOISE)return 1;
                if(arrival==Arrival.POLL){System.arraycopy(remote.poll(),0,b,0,11);return 11;}
                returned=true;return word(b,missing);
            }
            public int readFor(byte[] b,long wait){
                if(next<0){next=0;System.arraycopy(remote.poll(),0,b,0,11);return 11;}
                if(next==missing)next++;
                if(next==missing+2&&!timeout){
                    timeout=true;assert wait==45||wait==90:wait;
                    now+=wait+late;
                    if(arrival==Arrival.AFTER_POLL){System.arraycopy(remote.poll(),0,b,0,11);return 11;}
                    if(queued)return 0;
                    returned=true;return word(b,missing);
                }
                if(next<18)return word(b,next++);
                running=false;return 0;
            }
        }
        Peer peer=new Peer();
        new P25Receiver(radio,this,()->now).run(peer);
        boolean eligible=late<20&&missing!=14;
        boolean repair=eligible&&(arrival==Arrival.DIRECT||arrival==Arrival.QUEUED||arrival==Arrival.AFTER_POLL);
        assert peer.reads==(eligible&&queued?1:0);
        assert beats==(arrival==Arrival.AFTER_POLL||eligible&&arrival==Arrival.POLL?1:0);
        if(wrongGroup||missing==14)assert words.isEmpty():words;
        else{
            assert words.size()==18:words;
            for(int k=0;k<18;k++)assert words.get(k)==(k==missing&&!repair?-1:k):missing+" "+late+" "+words;
        }
        assert peer.returned==(!queued||repair);
    }
    public static void main(String[] args)throws Exception{
        for(int slot=5;slot<=16;slot++)for(int late:new int[]{0,19,20})
            for(Arrival arrival:Arrival.values())for(boolean wrong:new boolean[]{false,true})
                new P25ReceiverTest().deadlineWord(slot,late,arrival,wrong);
        System.out.println("PASS 432 P25 selector and queued deadline cases, group isolation and late marker rejection");
        for(int i=0;i<3;i++)new P25ReceiverTest().run(i);
        new P25ReceiverTest().queuedUdp();
        for(int n:new int[]{9,18})new P25ReceiverTest().queued(n,false,true);
        new P25ReceiverTest().queued(18,false,false);
        new P25ReceiverTest().queued(18,true,true);
        System.out.println("PASS P25 heartbeat after one or two queued bursts, absent reply and repeated slot limit");
        System.out.println("PASS P25 unbound peer, pre-link rejection, polling, idle loss, explicit disconnect and cleanup");
    }
}
