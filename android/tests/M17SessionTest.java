package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

final class M17SessionTest {
    static final class Wire extends DatagramSocket {
        final Master m;
        final List<byte[]> sent=new ArrayList<>();
        int step;
        Wire(Master m)throws SocketException{super((SocketAddress)null);this.m=m;}
        @Override public boolean isConnected(){return true;}
        @Override public void setSoTimeout(int timeout){}
        @Override public void send(DatagramPacket packet){
            assert !isBound()&&packet.getAddress()==null;
            sent.add(Arrays.copyOfRange(packet.getData(),packet.getOffset(),packet.getOffset()+packet.getLength()));
        }
        @Override public void receive(DatagramPacket packet)throws IOException{
            String text;
            switch(step++){
              case 0:
                assert sent.size()==1&&Arrays.equals(sent.get(0),m.m17.radio.connect());
                assert !m.connected;text="ACKN";break;
              case 1:
                assert m.connected;
                m.lastAck=Master.now()-15000;text="PING123456";break;
              case 2:
                assert sent.size()==2&&Arrays.equals(sent.get(1),m.m17.radio.pong());
                assert Master.now()-m.lastAck<1000;
                if(!m.listenOnly){
                    Press press=M17TransmitTest.press(m);
                    for(int i=0;i<10;i++)assert press.put(new byte[16]);
                    m.writeTail(new byte[16]);M17TransmitTest.finish(m);
                }else assert !m.unlockGroup(m.tg,60,true);
                text="DISC";break;
              default:throw new AssertionError();
            }
            System.arraycopy(text.getBytes(StandardCharsets.US_ASCII),0,packet.getData(),0,text.length());packet.setLength(text.length());
        }
    }
    // Distinct payload markers verify that a shared stream number never
    // routes the reply to the first speaker or creates phantom loss padding.
    static final class Replies implements Master.Listener {
        final List<String> heard=new ArrayList<>();
        final M17 first=new M17("K1XYZ",'D',"M17-M17",'C'),next=new M17("W2XYZ",'D',"M17-M17",'C');
        final M17Link link;
        int cases;
        Replies(M17Hosts.Entry entry){link=new Master("N0ABC",entry,'C',this).m17;}
        public boolean listenOnly(){return true;}
        public void online(){}
        public void failed(String why){throw new AssertionError(why);}
        public void station(String name){heard.add(name);}
        public void audio(int source,byte[] data){heard.add(data==null?"end":data.length+":"+data[0]);}
        M17.Frame word(M17 sender,int seq,boolean last){
            boolean high=sender==first;
            byte[] speech=new byte[high?16:8];speech[0]=(byte)seq;
            return link.radio.parse(sender.voice(7,seq,last,high,speech),54);
        }
        void sweep(int[] order,int pos){
            if(pos<order.length){
                for(int j=pos;j<order.length;j++){
                    int value=order[j];order[j]=order[pos];order[pos]=value;
                    sweep(order,pos+1);
                    order[pos]=order[j];order[j]=value;
                }
                return;
            }
            for(boolean queued:new boolean[]{false,true}){
                M17Receiver.Stream stream=new M17Receiver.Stream(link);
                stream.accept(word(first,12,false),0);
                if(queued)stream.accept(word(first,14,true),29);
                int now=30;
                for(int i:order){
                    M17.Frame frame=i==5?word(first,13,!queued):word(next,i,i==4);
                    stream.accept(frame,now++);stream.accept(frame,now++);
                }
                stream.expire(500);
                List<String> expected=new ArrayList<>(Arrays.asList("K1XYZ","16:12","16:13"));
                if(queued)expected.add("16:14");
                expected.addAll(Arrays.asList("end","W2XYZ","8:0","8:1","8:2","8:3","8:4","end"));
                assert heard.equals(expected):Arrays.toString(order)+" "+heard;
                cases++;heard.clear();
            }
        }
    }
    // A held key must yield to a competing station, but a delayed reply
    // from the previous private test must not interrupt a new test.
    static final class Overlap implements Master.Listener,ReflectorPeer {
        final Master m;
        final boolean echo,release;
        final M17 remote=new M17("K1XYZ",'D',"M17-M17",'C');
        int step,heard,voice;
        Press press;
        Overlap(M17Hosts.Entry entry,boolean echo,boolean release){
            this.echo=echo;this.release=release;
            m=new Master("N0ABC",entry,echo?'A':'C',this,echo);
        }
        public void online(){}
        public void failed(String why){throw new AssertionError(why);}
        public void audio(int id,byte[] speech){
            if(speech!=null){assert speech[0]==42;heard++;}
        }
        public void send(byte[] data){if(data.length==54)voice++;}
        byte[] incoming(int n,boolean last,int mark){
            byte[] pcm=new byte[16];pcm[0]=(byte)mark;
            byte[] packet=(echo?m.m17.radio:remote).voice(17,n,last,true,pcm);
            if(echo){
                Arrays.fill(packet,6,12,(byte)255);
                int sum=M17.crc(packet,52);
                packet[52]=(byte)(sum>>8);packet[53]=(byte)sum;
            }
            assert m.m17.radio.parse(packet,54)!=null;
            return packet;
        }
        public int readFor(byte[] b,long wait)throws IOException{
            byte[] packet;
            switch(step++){
                case 0:packet="ACKN".getBytes(StandardCharsets.US_ASCII);break;
                case 1:
                    assert m.unlockGroup(m.tg,60,true)&&m.reserve();
                    press=new Press(m,()->true,60);
                    assert press.put(new byte[16])&&m.transmitting();
                    packet=incoming(0,false,99);packet[40]^=1;break;
                case 2:
                    assert m.transmitting()&&press.put(new byte[16]);
                    packet=incoming(0,false,echo?99:42);break;
                case 3:
                    if(echo){
                        assert heard==0&&m.transmitting()&&press.put(new byte[16]);
                        press.tail(new byte[16],()->{},()->true);
                        // A fast reply can arrive between the last write and endCall.
                        packet=incoming(0,false,42);
                    }else{
                        assert heard==1&&!m.transmitting()&&m.occupied();
                        try{
                            if(release)press.tail(new byte[16],()->{},()->true);
                            else press.put(new byte[16]);
                            throw new AssertionError("M17 sent over caller");
                        }catch(IOException busy){assert busy.getMessage().contains("Channel busy");}
                        packet=incoming(1,true,42);
                    }
                    break;
                case 4:
                    m.endCall();m.releaseGroup();
                    assert voice==(echo?4:2)&&heard==(echo?1:2);
                    packet="DISC".getBytes(StandardCharsets.US_ASCII);break;
                default:throw new AssertionError();
            }
            System.arraycopy(packet,0,b,0,packet.length);return packet.length;
        }
        void check()throws IOException{
            try{m.m17.receive(this);throw new AssertionError();}
            catch(IOException e){assert e.getMessage().equals("M17 reflector closed connection"):e;}
            assert step==5&&!m.connected&&!m.transmitting();
        }
    }
    public static void main(String[] args)throws Exception{
        var entry=new M17Hosts(Files.newInputStream(Path.of(args.length==0?"assets/m17.tsv":args[0]))).lookup("M17-M17",'C');
        new Overlap(entry,false,false).check();
        new Overlap(entry,false,true).check();
        new Overlap(entry,true,false).check();
        System.out.println("PASS M17 overlap on held PTT and release, early Parrot echo and immediate return");
        Replies replies=new Replies(entry);
        replies.sweep(new int[]{0,1,2,3,4,5},0);
        assert replies.cases==1440;
        System.out.println("PASS 1440 M17 handoffs through the audio listener with matching stream numbers, caller labels and exact packet markers");
        M17 remote=new M17("K1XYZ",'D',"M17-M17",'C');
        for(boolean locked:new boolean[]{false,true}){
            Master master=new Master("N0ABC",entry,'C',new Master.Listener(){
                public boolean listenOnly(){return locked;}
                public void online(){}
                public void failed(String why){throw new AssertionError();}
                public void audio(int source,byte[] data){throw new AssertionError();}
            });
            try(Wire wire=new Wire(master)){
                try{master.m17.receive(new TestPeer(wire));throw new AssertionError();}
                catch(IOException e){assert e.getMessage().equals("M17 reflector closed connection"):e;}
                assert !master.connected&&!master.enabled()&&!master.reserve()&&!wire.isBound();
                assert wire.sent.size()==(locked?2:13);
                for(int i=2;i<wire.sent.size();i++){
                    M17.Frame frame=remote.parse(wire.sent.get(i),54);
                    assert frame!=null&&frame.sequence==i-2&&frame.last==(i==12);
                }
            }
        }
        System.out.println("PASS unbound socket handshake, PING freshness, PONG, 11 voice packets or none in RX only, remote close and TX lock");
    }
}
