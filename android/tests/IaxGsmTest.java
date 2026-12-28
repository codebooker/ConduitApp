package local.relay.voice;

import java.util.Arrays;
import static local.relay.voice.IaxFrame.*;

public class IaxGsmTest {
    // The same two frames encoded by libgsm 1.0.24 in standard and WAV49 mode.
    static final String STANDARD="d71d925cd9501406db6db6db5006792db76dffebb2c924924920f0286e8a4936dbd71d925d19aa453925b76dffebe5c96ddbff3ced0312092924e4b0a2a4dc92ddb7";
    static final String WAV="5c27d3cd820214dbb66ddb8602e664dbdafe5fbf92244992248127c8572469dbc675321d2d555446b2adedfff55fc8b6f67f9e7631122491a491d82aa48d646bfb";
    static byte[] bytes(String hex){
        byte[] b=new byte[hex.length()/2];
        for(int j=0;j<b.length;j++)b[j]=(byte)Integer.parseInt(hex.substring(j*2,j*2+2),16);
        return b;
    }
    static void check(boolean condition){if(!condition)throw new AssertionError();}
    static void verify(){
        byte[] expected=bytes(STANDARD),ms=bytes(WAV);
        check(Arrays.equals(IaxCodec.normalize(ms),expected));
        byte[] triple=new byte[195],reference=new byte[198];
        for(int i=0;i<3;i++){
            System.arraycopy(ms,0,triple,i*65,65);
            System.arraycopy(expected,0,reference,i*66,66);
        }
        check(Arrays.equals(IaxCodec.normalize(triple),reference));
        for(int i=0;i<=205;i++){
            byte[] buf=new byte[i];
            check(IaxCodec.validGsm(buf)==(IaxCodec.normalize(buf)!=null));
            check((IaxCodec.normalize(buf)!=null)==(i==65||i==130||i==195));
        }
        try(GsmVoice a=new GsmVoice();GsmVoice b=new GsmVoice()){
            for(int f=0;f<2;f++){
                short[] pcm=new short[160];
                for(int i=0;i<160;i++)pcm[i]=(short)(((i+f*160)*137%16000)-8000);
                check(Arrays.equals(a.encodeFrame(pcm),Arrays.copyOfRange(expected,f*33,f*33+33)));
            }
            byte[] bad=reference.clone();bad[165]=1;
            try{a.decodeFrames(bad);throw new AssertionError();}catch(IllegalArgumentException good){}
            short[] decoded=a.decodeFrames(reference);
            check(decoded.length==960);
            for(int f=0;f<6;f++)check(Arrays.equals(Arrays.copyOfRange(decoded,f*160,f*160+160),
                b.decodeFrames(Arrays.copyOfRange(reference,f*33,f*33+33))));
        }
    }
    static void session(boolean locked)throws Exception{
        IaxCallTest t=new IaxCallTest();
        t.setup(locked,IaxCodec.GSM);
        try(IaxCall call=t.call;GsmVoice comparison=new GsmVoice()){
            t.from(3,2,CONTROL,KEY,15,EMPTY);
            t.from(4,2,VOICE,2,30,bytes(WAV));
            check(Arrays.equals(t.audio.get(0),comparison.decodeFrames(bytes(STANDARD))));
            call.accept(IaxCallTest.parse(mini(567,70,new byte[33])),70);
            call.accept(IaxCallTest.parse(mini(567,70,bytes(STANDARD))),70);
            check(t.audio.size()==2&&Arrays.equals(t.audio.get(1),comparison.decodeFrames(bytes(STANDARD))));
            t.from(5,2,VOICE,4,110,new byte[160]);
            check(t.audio.size()==3&&t.audio.get(2).length==160);
            t.from(6,2,CONTROL,UNKEY,130,EMPTY);
            if(locked){IaxCallTest.denied(()->call.transmit(new short[160],131));return;}
            for(int f=0;f<2;f++){
                short[] pcm=new short[160];
                for(int i=0;i<160;i++)pcm[i]=(short)(((i+f*160)*137%16000)-8000);
                call.transmit(pcm,131+20*f);
                check(f==0?!t.last().mini&&t.last().code==2:t.last().mini);
                check(Arrays.equals(t.last().data,Arrays.copyOfRange(bytes(STANDARD),f*33,f*33+33)));
            }
            call.release(180);check(t.last().code==UNKEY);
        }
    }
    static void reordered()throws Exception{
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.GSM);
        try(IaxCall call=t.call;GsmVoice reference=new GsmVoice()){
            byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
            t.from(3,2,VOICE,2,30,bytes(WAV));
            call.accept(IaxCallTest.parse(mini(567,90,new byte[33])),39);
            call.accept(IaxCallTest.parse(mini(567,90,b)),40);
            call.accept(IaxCallTest.parse(mini(567,90,a)),41);
            call.accept(IaxCallTest.parse(mini(567,70,new byte[33])),42);
            check(t.audio.size()==1);
            call.accept(IaxCallTest.parse(mini(567,70,a)),43);
            check(t.audio.size()==3);
            check(Arrays.equals(t.audio.get(0),reference.decodeFrames(pair)));
            check(Arrays.equals(t.audio.get(1),reference.decodeFrames(a)));
            check(Arrays.equals(t.audio.get(2),reference.decodeFrames(b)));
        }
    }
    // The packet with the codec change may arrive after both copies of
    // the next mini. The previous codec cannot decide which copy to play.
    static void duplicateTransition()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        byte[] pcm=IaxJitterTest.packet(3);
        for(boolean intoGsm:new boolean[]{true,false})for(boolean beforeKey:new boolean[]{false,true}){
            IaxCallTest t=new IaxCallTest();
            t.setup(true,intoGsm?IaxCodec.ULAW:IaxCodec.GSM);
            try(IaxCall call=t.call;GsmVoice reference=new GsmVoice()){
                int seq=3;
                t.from(seq++,2,CONTROL,KEY,20,EMPTY);
                t.from(seq++,2,VOICE,intoGsm?4:2,30,intoGsm?pcm:a);
                if(!intoGsm)reference.decodeFrames(a);
                if(beforeKey)t.from(seq++,2,CONTROL,UNKEY,45,EMPTY);
                int stamp=beforeKey?200:50;
                call.accept(IaxCallTest.parse(mini(567,stamp+20,intoGsm?new byte[33]:pcm)),stamp+21);
                call.accept(IaxCallTest.parse(mini(567,stamp+20,b)),stamp+22);
                call.accept(IaxCallTest.parse(mini(567,stamp+20,a)),stamp+23);
                if(beforeKey)call.accept(IaxCallTest.parse(full(567,321,stamp,seq++,2,CONTROL,KEY,EMPTY)),stamp+24);
                check(t.audio.size()==1);
                call.accept(IaxCallTest.parse(full(567,321,stamp,seq,2,VOICE,intoGsm?2:8,intoGsm?a:pcm)),stamp+25);
                check(t.audio.size()==3);
                check(Arrays.equals(t.audio.get(1),intoGsm?reference.decodeFrames(a):G711.ALAW.decode(pcm)));
                check(Arrays.equals(t.audio.get(2),intoGsm?reference.decodeFrames(b):G711.ALAW.decode(pcm)));
                call.accept(IaxCallTest.parse(mini(567,stamp+40,intoGsm?a:pcm)),stamp+41);
                check(t.audio.size()==4);
                check(Arrays.equals(t.audio.get(3),intoGsm?reference.decodeFrames(a):G711.ALAW.decode(pcm)));
            }
        }
        System.out.println("PASS IAX duplicate repair across delayed GSM and G.711 switches during speech and before KEY");
    }
    private static int permutations;
    private static void sweep(int[] order,int pos)throws Exception{
        if(pos<order.length){
            for(int j=pos;j<order.length;j++){
                int tmp=order[pos];order[pos]=order[j];order[j]=tmp;
                sweep(order,pos+1);
                order[j]=order[pos];order[pos]=tmp;
            }
            return;
        }
        for(long base:new long[]{65500,0xffffffdcL})for(IaxCodec a:IaxCodec.values())for(IaxCodec b:IaxCodec.values())if(a!=b){
            IaxCallTest test=new IaxCallTest();
            test.setup(true,a);
            try(IaxCall call=test.call;GsmVoice reference=new GsmVoice()){
                short[][] expected=new short[7][];
                IaxFrame[] frames=new IaxFrame[7];
                for(int i=0;i<7;i++){
                    IaxCodec fmt=i<3?a:b;
                    int k=(i%2)*33;
                    byte[] payload=fmt==IaxCodec.GSM?Arrays.copyOfRange(bytes(STANDARD),k,k+33):IaxJitterTest.packet(i);
                    expected[i]=fmt==IaxCodec.GSM?reference.decodeFrames(payload):fmt.law.decode(payload);
                    long time=base+20*i;
                    frames[i]=IaxCallTest.parse(i==0||i==3?full(567,321,time,i==0?3:4,2,VOICE,fmt.mask,payload):mini(567,time,payload));
                }
                call.accept(frames[0],18);
                int now=20;
                for(int i:order){
                    IaxFrame frame=frames[i];
                    // Mix in a conflicting copy. GSM has a detectable invalid
                    // header, while either byte stream is legal G.711.
                    if(frame.mini){
                        boolean gsm=(i<3?a:b)==IaxCodec.GSM;
                        byte[] alternate=gsm?new byte[33]:Arrays.copyOf(bytes(STANDARD),33);
                        IaxFrame other=IaxCallTest.parse(mini(567,frame.time,alternate));
                        call.accept(gsm?other:frame,now++);
                        call.accept(gsm?frame:other,now++);
                    }else call.accept(frame,now++);
                    call.accept(frame,now++);
                }
                if(test.audio.size()!=7)throw new AssertionError(Arrays.toString(order)+" "+test.audio.size());
                for(int i=0;i<7;i++)if(!Arrays.equals(test.audio.get(i),expected[i]))throw new AssertionError(a+" "+b+" "+Arrays.toString(order)+" "+i);
                permutations++;
            }
        }
    }
    static void transition()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.ULAW);
        try(IaxCall call=t.call;GsmVoice reference=new GsmVoice()){
            t.from(3,2,VOICE,4,30,new byte[160]);
            call.accept(IaxCallTest.parse(mini(567,70,b)),40);
            call.accept(IaxCallTest.parse(full(567,321,50,4,2,VOICE,2,a)),41);
            check(t.audio.size()==3);
            check(Arrays.equals(t.audio.get(1),reference.decodeFrames(a)));
            check(Arrays.equals(t.audio.get(2),reference.decodeFrames(b)));
            byte[] pcm=IaxJitterTest.packet(4);
            call.accept(IaxCallTest.parse(mini(567,110,pcm)),45);
            call.accept(IaxCallTest.parse(full(567,321,90,5,2,VOICE,8,pcm)),46);
            check(t.audio.size()==5);
            check(Arrays.equals(t.audio.get(4),G711.ALAW.decode(pcm)));
        }
        System.out.println("PASS IAX reordered U-law to GSM to A-law, exact predictor and PCM, repaired duplicate");
    }
    static void opening()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.ULAW);
        try(IaxCall call=t.call;GsmVoice reference=new GsmVoice()){
            call.accept(IaxCallTest.parse(mini(567,65540,new byte[33])),16);
            call.accept(IaxCallTest.parse(mini(567,65540,b)),17);
            call.accept(IaxCallTest.parse(mini(567,65560,bytes(WAV))),18);
            t.from(3,2,CONTROL,KEY,20,EMPTY);
            call.accept(IaxCallTest.parse(full(567,321,65520,4,2,VOICE,2,a)),23);
            check(t.audio.size()==3);
            check(Arrays.equals(t.audio.get(0),reference.decodeFrames(a)));
            check(Arrays.equals(t.audio.get(1),reference.decodeFrames(b)));
            check(Arrays.equals(t.audio.get(2),reference.decodeFrames(pair)));
        }
        System.out.println("PASS IAX delayed KEY before GSM codec selection, repaired opening mini and exact WAV49 predictor");
    }
    static void crossedEnd()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        for(boolean immediate:new boolean[]{false,true}){
            IaxCallTest t=new IaxCallTest();t.setup(true,IaxCodec.GSM);
            try(IaxCall c=t.call;GsmVoice reference=new GsmVoice()){
                t.from(3,2,CONTROL,KEY,15,EMPTY);
                t.from(4,2,VOICE,2,30,a);
                c.accept(IaxCallTest.parse(mini(567,90,a)),92);
                t.from(5,2,CONTROL,UNKEY,110,EMPTY);
                c.accept(IaxCallTest.parse(mini(567,120,b)),121);
                check(t.busy&&t.audio.size()==1);
                if(!immediate){
                    c.accept(IaxCallTest.parse(mini(567,50,bytes(WAV))),122);
                    check(!t.busy&&t.audio.size()==3);
                }
                c.accept(IaxCallTest.parse(full(567,321,120,6,2,CONTROL,KEY,EMPTY)),124);
                check(t.busy&&t.audio.size()==4);
                check(Arrays.equals(t.audio.get(0),reference.decodeFrames(a)));
                if(immediate)check(t.audio.get(1).length==320&&t.audio.get(1)[100]==0);
                else check(Arrays.equals(t.audio.get(1),reference.decodeFrames(pair)));
                check(Arrays.equals(t.audio.get(2),reference.decodeFrames(a)));
                check(Arrays.equals(t.audio.get(3),reference.decodeFrames(b)));
            }
        }
        System.out.println("PASS GSM final WAV49 burst after UNKEY and independent next KEY with exact predictor order");
    }
    static void nextReply()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        IaxCallTest t=new IaxCallTest();
        t.setup(true,IaxCodec.GSM);
        try(IaxCall c=t.call;GsmVoice reference=new GsmVoice()){
            t.from(3,2,CONTROL,KEY,15,EMPTY);
            t.from(4,2,VOICE,2,30,a);
            check(Arrays.equals(t.audio.get(0),reference.decodeFrames(a)));
            t.from(5,2,CONTROL,UNKEY,50,EMPTY);
            // Idle frames must advance the predictor exactly once without playback.
            for(int i=0;i<10;i++){
                c.accept(IaxCallTest.parse(mini(567,50+20*i,b)),50+20*i);
                reference.decodeFrames(b);
            }
            c.accept(IaxCallTest.parse(mini(567,270,b)),271);
            c.accept(IaxCallTest.parse(mini(567,250,new byte[33])),272);
            c.accept(IaxCallTest.parse(mini(567,250,a)),273);
            check(t.audio.size()==1);
            c.accept(IaxCallTest.parse(full(567,321,250,6,2,CONTROL,KEY,EMPTY)),275);
            check(t.audio.size()==3);
            check(Arrays.equals(t.audio.get(1),reference.decodeFrames(a)));
            check(Arrays.equals(t.audio.get(2),reference.decodeFrames(b)));
        }
        System.out.println("PASS IAX resumed GSM after idle packets, silent predictor advance, duplicate repair and late key");
    }
    // Deliver 2.4 seconds across the AppAuth acceptance boundary through
    // the actual link packetizer. Reference decode is independent of Relay's call.
    static final class PublicSpeech implements Master.Listener,ReflectorPeer {
        final Master master;
        final IaxCodec codec;
        final int frames;
        final byte[][] wire;
        final short[][] reference=new short[120][];
        long now;
        int step,received,ends;
        boolean online;
        PublicSpeech(IaxCodec codec,int frames){
            this.codec=codec;this.frames=frames;
            IaxNode node=new IaxNode(Destination.aslCode("12345"),(AslRoute.Access)(s,n,r)->{throw new AssertionError();});
            master=new Master("N0ABC",node,null,this);
            wire=new byte[120/frames][];
            try(GsmVoice encoder=new GsmVoice();GsmVoice decoder=new GsmVoice()){
                for(int i=0;i<120;i++){
                    short[] pcm=new short[160];
                    for(int j=0;j<160;j++)pcm[j]=(short)(9000*Math.sin(.15*j+i));
                    byte[] data=codec==IaxCodec.GSM?encoder.encodeFrame(pcm):codec.law.encode(pcm);
                    reference[i]=codec==IaxCodec.GSM?decoder.decodeFrames(data):codec.law.decode(data);
                    if(i%frames==0)wire[i/frames]=new byte[frames*data.length];
                    System.arraycopy(data,0,wire[i/frames],(i%frames)*data.length,data.length);
                }
            }
        }
        // Use the same simulated clock for packet arrival and PCM expiry.
        public long elapsedTimeMs(){return now;}
        public boolean listenOnly(){return true;}
        public void online(){assert now>=1620&&master.connected&&!online;online=true;}
        public void failed(String reason){throw new AssertionError(reason);}
        public void audio(int from,byte[] bytes){
            assert online&&master.connected&&!master.enabled();
            if(bytes==null){ends++;return;}
            assert ends==0&&Arrays.equals(reference[received],IaxLink.unpack(bytes)):codec+" "+frames+" "+received;
            received++;
        }
        public void send(byte[] data){assert parse(data,data.length).type==IAX;}
        public int readFor(byte[] buffer,long wait){
            int i=step++-2;
            byte[] packet;
            if(i==-2){now=10;packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,codec.mask,4).bytes());}
            else if(i==-1){now=20;packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);}
            else if(i<wire.length){
                now=21+i*frames*20;
                packet=i==0?full(47,99,now,2,1,VOICE,codec.mask,wire[i]):mini(47,now,wire[i]);
            }else if(i==wire.length){now=2421;packet=full(47,99,now,3,1,CONTROL,UNKEY,EMPTY);}
            else{master.disconnect();return 0;}
            System.arraycopy(packet,0,buffer,0,packet.length);return packet.length;
        }
        void verify()throws Exception{
            IaxPeer peer=new IaxPeer(99,"N0ABC","allstar-public","s","allstar-public",new byte[]{1},true,master.iax,()->now,master);
            byte[] token=new byte[64];Arrays.fill(token,(byte)'a');peer.appAuth("12345",token);
            peer.run(this);assert received==120&&ends==1&&!master.connected;
            master.iax.peer.close();
        }
    }
    // Reliable idle voice can lag behind the next reply's mini frames.
    // Check that each side of the format boundary uses its own decoder.
    static void idleTransition()throws Exception{
        byte[] pair=bytes(STANDARD),a=Arrays.copyOf(pair,33),b=Arrays.copyOfRange(pair,33,66);
        for(IaxCodec old:IaxCodec.values())for(IaxCodec next:IaxCodec.values())
        for(long base:new long[]{0,65440,0xffffffA0L})for(boolean reverse:new boolean[]{false,true})
        for(boolean repeat:new boolean[]{false,true}){
            IaxCallTest t=new IaxCallTest();
            t.setup(true,old);
            try(IaxCall c=t.call;GsmVoice ref=new GsmVoice()){
                byte[] prior=old==IaxCodec.GSM?a:IaxJitterTest.packet(0);
                byte[] idle=next==IaxCodec.GSM?b:IaxJitterTest.packet(1);
                byte[] first=next==IaxCodec.GSM?a:IaxJitterTest.packet(2);
                byte[] second=next==IaxCodec.GSM?b:IaxJitterTest.packet(3);
                c.accept(IaxCallTest.parse(full(567,321,base+20,3,2,CONTROL,KEY,EMPTY)),20);
                c.accept(IaxCallTest.parse(full(567,321,base+30,4,2,VOICE,old.mask,prior)),30);
                c.accept(IaxCallTest.parse(full(567,321,base+50,5,2,CONTROL,UNKEY,EMPTY)),50);
                c.accept(IaxCallTest.parse(mini(567,base+50,prior)),51);
                if(old==IaxCodec.GSM){ref.advanceFrames(prior);ref.advanceFrames(prior);}
                // The full frame must win over a conflicting copy at its timestamp.
                c.accept(IaxCallTest.parse(mini(567,base+70,a)),71);
                c.accept(IaxCallTest.parse(mini(567,base+90,idle)),90);
                c.accept(IaxCallTest.parse(mini(567,base+(reverse?130:110),reverse?second:first)),131);
                c.accept(IaxCallTest.parse(mini(567,base+(reverse?110:130),reverse?first:second)),132);
                c.accept(IaxCallTest.parse(full(567,321,base+70,6,2,VOICE,next.mask,idle)),133);
                check(t.audio.size()==1&&!t.busy);
                if(next==IaxCodec.GSM){ref.advanceFrames(idle);ref.advanceFrames(idle);}
                int seq=7;
                if(reverse)c.accept(IaxCallTest.parse(full(567,321,base+90,seq++,2,VOICE,2,new byte[33])),134);
                if(repeat)c.accept(IaxCallTest.parse(full(567,321,base+100,seq++,2,CONTROL,UNKEY,EMPTY)),134);
                c.accept(IaxCallTest.parse(full(567,321,base+110,seq,2,CONTROL,KEY,EMPTY)),135);
                if(!t.busy||t.audio.size()!=3)throw new AssertionError(old+" -> "+next+" opening lost, blocks "+t.audio.size());
                check(Arrays.equals(t.audio.get(1),next==IaxCodec.GSM?ref.decodeFrames(first):next.law.decode(first)));
                check(Arrays.equals(t.audio.get(2),next==IaxCodec.GSM?ref.decodeFrames(second):next.law.decode(second)));
            }
        }
        System.out.println("PASS 108 delayed idle full frames across IAX codecs, mini and full timestamp wraps and inverted replies");
    }
    static void idleHistory(){
        byte[] pair=bytes(STANDARD);
        try(GsmVoice reference=new GsmVoice();GsmVoice idle=new GsmVoice()){
            for(int n=1;n<=6;n++){
                byte[] packet=new byte[n*33];
                for(int i=0;i<n;i++)System.arraycopy(pair,(i%2)*33,packet,i*33,33);
                for(int i=0;i<100;i++){
                    reference.decodeFrames(packet);
                    idle.advanceFrames(packet);
                }
                byte[] broken=packet.clone();
                broken[broken.length-33]=0;
                check(!IaxCodec.validGsm(broken));
                try{idle.advanceFrames(broken);throw new AssertionError();}
                catch(IllegalArgumentException expected){}
                check(Arrays.equals(reference.decodeFrames(pair),idle.decodeFrames(pair)));
            }
        }
        System.out.println("PASS 2100 idle GSM frames, malformed tail rejected before history change and exact resumed speech");
    }
    static void overlap()throws Exception{
        for(boolean packed:new boolean[]{true,false})for(int offset:new int[]{20,30,40,50})
        for(boolean queued:new boolean[]{false,true}){
            IaxCallTest t=new IaxCallTest();
            t.setup(true,IaxCodec.GSM);
            try(IaxCall c=t.call;GsmVoice reference=new GsmVoice()){
                byte[] pair=bytes(STANDARD);
                byte[] triple=Arrays.copyOf(pair,99);
                System.arraycopy(pair,0,triple,66,33);
                t.from(3,2,VOICE,2,100,pair);
                check(Arrays.equals(t.audio.get(0),reference.decodeFrames(pair)));
                IaxFrame late=IaxCallTest.parse(mini(567,140+offset,packed?bytes(WAV):pair));
                if(queued)c.accept(late,110);
                t.from(4,2,VOICE,2,140,triple);
                if(!queued)c.accept(late,141);
                check(Arrays.equals(t.audio.get(1),reference.decodeFrames(triple)));
                if(offset>20){
                    int samples=(60-offset)*8;
                    short[] fresh=reference.decodeFrames(Arrays.copyOfRange(pair,samples/160*33,66));
                    check(Arrays.equals(t.audio.get(2),Arrays.copyOfRange(fresh,samples%160,fresh.length)));
                }
                c.accept(IaxCallTest.parse(mini(567,180+offset,pair)),142);
                check(t.gaps==0&&t.audio.size()==(offset==20?3:4));
                check(Arrays.equals(t.audio.get(t.audio.size()-1),reference.decodeFrames(pair)));
            }
        }
        System.out.println("PASS 16 GSM and WAV49 overlaps with exact subsequent decoder history");
    }
    public static void main(String[] args)throws Exception{
        overlap();
        idleTransition();
        idleHistory();
        for(IaxCodec c:IaxCodec.values())for(int n=1;n<=6;n++)new PublicSpeech(c,n).verify();
        System.out.println("PASS 2160 exact AppAuth PCM blocks across confirmation for G.711 and GSM, 20 to 120 ms packets");
        permutations=0;
        sweep(new int[]{1,2,3,4,5,6},0);
        check(permutations==8640);
        System.out.println("PASS 8640 IAX reorderings across six codec changes, conflicting copies, timestamp wraps and exact decoded speech");
        verify();crossedEnd();nextReply();opening();reordered();transition();duplicateTransition();session(false);session(true);
        System.out.println("PASS IAX GSM negotiation, native reference frames, WAV49, full and mini, codec change, malformed and locked calls");
    }
}
