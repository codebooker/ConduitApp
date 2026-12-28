package local.relay.voice;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

public final class HomebrewTest {
    static final int SRC=1234567,ENDPOINT=123456712,DEST=Destination.TGIF+91;
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static void reject(Runnable r){
        try{r.run();throw new AssertionError();}catch(IllegalArgumentException expected){}
    }
    static void payload(byte[] packet,int sequence,int slot,int flag,int number){
        ByteBuffer b=ByteBuffer.wrap(packet);
        check(packet.length==55&&b.getInt()==0x444d5244);
        check((packet[4]&255)==(sequence&255));
        check((b.getInt(4)&0xffffff)==SRC&&(b.getInt(7)&0xffffff)==number);
        check(b.getInt(11)==ENDPOINT&&b.getInt(16)!=0);
        check((packet[15]&255)==((slot-1)*128+flag));
    }
    public static void verify()throws IOException{
        List<byte[]> out=new ArrayList<>();
        reject(()->new HomebrewSender(SRC,ENDPOINT+100,2,out::add));
        reject(()->new HomebrewSender(SRC,ENDPOINT,3,out::add));
        for(int slot:new int[]{1,2}){
            var sender=new HomebrewSender(SRC,ENDPOINT,slot,out::add);
            sender.begin(91);check(out.isEmpty());
            byte[] pcm=new byte[27];
            for(int i=1;i<=3000;i++){
                for(int j=0;j<27;j++)pcm[j]=(byte)(i*17+j);
                sender.voice(pcm,i==3000);
                byte[] packet=out.get(i);
                int phase=(i-1)%6;
                payload(packet,i,slot,phase==0?16:phase,91);
                check(ByteBuffer.wrap(out.get(0)).getInt(16)==ByteBuffer.wrap(packet).getInt(16));
                for(int j=0;j<27;j++){
                    int b=j<13?packet[j+20]:j==13?(packet[33]&240)|(packet[39]&15):packet[j+26];
                    check(pcm[j]==(byte)b);
                }
            }
            check(out.size()==3002);payload(out.get(0),0,slot,33,91);payload(out.get(3001),3001,slot,34,91);
            int old=ByteBuffer.wrap(out.get(0)).getInt(16);out.clear();
            sender.begin(3100);sender.voice(pcm,false);sender.cancel();
            check(out.size()==2&&ByteBuffer.wrap(out.get(0)).getInt(16)!=old);out.clear();
        }
    }
    private static final class NativeReply implements Master.Listener {
        int next;
        final byte[][] expected=new byte[3][27];
        public boolean listenOnly(){return true;}
        public void online(){}
        public void failed(String reason){throw new AssertionError(reason);}
        public void audio(int id,byte[] data){
            assert id==(next<2?2345678:3456789);
            if(next==1||next==4)assert data==null;
            else assert Arrays.equals(expected[next==0?0:next-1],data);
            next++;
        }
        void run()throws Exception{
            Random rand=new Random(295);
            int count=0;
            for(Destination.Network net:Destination.Network.values())if(net!=Destination.Network.BM)
            for(int slot=1;slot<=2;slot++)for(int at=0;at<=750;at++){
                next=0;
                for(byte[] b:expected)rand.nextBytes(b);
                List<byte[]> a=new ArrayList<>(),b=new ArrayList<>();
                HomebrewSender first=new HomebrewSender(2345678,234567801,slot,a::add);
                HomebrewSender second=new HomebrewSender(3456789,345678901,slot,b::add);
                first.begin(91);first.voice(expected[0],true);
                second.begin(91);second.voice(expected[1],false);second.voice(expected[2],true);
                // Keep the test deterministic even if the random stream IDs collide.
                if(ByteBuffer.wrap(a.get(1)).getInt(16)==ByteBuffer.wrap(b.get(1)).getInt(16)){
                    at--;continue;
                }
                Master m=new Master("N0ABC",123456701,"127.0.0.1",62031,net.group(91),new byte[]{0},this);
                m.tgif.parse(a.get(0),0);m.tgif.parse(a.get(1),0);
                m.tgif.parse(b.get(2),at);m.tgif.parse(b.get(1),at+30);m.tgif.parse(b.get(3),at+90);
                m.tgif.advance(at+130);
                assert next==5:at;
                count++;
            }
            System.out.println("PASS "+count+" native Homebrew handoffs with all 27 bytes intact, both slots, no external traffic");
        }
    }
    public static void main(String[] args)throws Exception{
        verify();
        new NativeReply().run();
        for(var net:Destination.Network.values())if(net!=Destination.Network.BM)exercise(net);
        System.out.println("PASS Homebrew 6000 native speech blocks, both slots, ID and suffix, PTT, four network filters, receive collision and link failure");
    }
    static void exercise(Destination.Network net)throws Exception{
        int selected=net.group(91);
        List<byte[]> out=new ArrayList<>(),received=new ArrayList<>();
        Master m=new Master("N0ABC",ENDPOINT,"fixture.invalid",62031,selected,new byte[]{1},new Master.Listener(){
            public void online(){}
            public void failed(String message){throw new AssertionError();}
            public void audio(int source,byte[] bytes){received.add(bytes);}
        });
        assert !m.connected&&!m.unlockGroup(selected,60,true);
        m.tgif.linked(out::add);
        assert !m.listenOnly&&!m.unlockGroup(91,60,true)&&m.unlockGroup(selected,60,true);
        assert m.reserve();
        Press gate=new Press(m,()->true,60);
        byte[] speech=new byte[27];Arrays.fill(speech,(byte)51);
        assert gate.put(speech)&&!m.tune(selected+1);
        m.writeTail(new byte[27]);m.endCall();m.releaseGroup();
        assert out.size()==4;
        payload(out.get(0),0,2,33,91);payload(out.get(3),3,2,34,91);
        for(byte[] p:out)m.tgif.parse(p);
        assert received.isEmpty();
        assert m.unlockGroup(selected,60,true)&&m.reserve();
        for(byte[] p:out){
            p[7]++;m.tgif.parse(p);
            if(p==out.get(0))assert m.occupied()&&!m.canStart()&&received.isEmpty();
        }
        assert received.size()==3&&Arrays.equals(received.get(0),speech)&&received.get(2)==null;
        assert !m.canStart()&&m.occupied();
        m.releaseGroup();out.clear();m.occupiedUntil=0;
        for(var other:Destination.Network.values())if(other!=net){
            assert !m.tune(other.group(91))&&!m.unlockGroup(other.group(91),60,true);
        }
        int next=net.group(3100);
        assert m.tune(next)&&m.filterChanged()&&out.isEmpty();
        assert !m.unlockGroup(selected,60,true)&&m.unlockGroup(next,60,true)&&m.reserve();
        assert new Press(m,()->true).put(speech);
        payload(out.get(0),0,2,33,3100);
        m.tgif.offline();
        M17SenderTest.blocked(()->m.writeTail(speech));m.endCall();
        assert out.size()==2&&!m.connected&&!m.enabled();

    }
}
