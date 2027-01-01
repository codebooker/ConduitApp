package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.swing.SwingUtilities;
import static local.relay.voice.QuickTune.Mode.M17;
import static local.relay.voice.QuickTune.Mode.YSF;

/** Native codec round trips using the Mac station editor and local UDP reflectors. */
public final class MacReflectorTest {
    Conduit app;
    Session session;
    DatagramSocket server;
    byte[] read()throws Exception{
        var packet=new DatagramPacket(new byte[512],512);
        server.receive(packet);
        if(!server.isConnected())server.connect(packet.getSocketAddress());
        return Arrays.copyOf(packet.getData(),packet.getLength());
    }
    void send(byte[] bytes)throws java.io.IOException{
        server.send(new DatagramPacket(bytes,bytes.length));
    }
    void voice(Master m)throws Exception{
        var speech=new ArrayList<byte[]>();
        int count=m.p25!=null?12:8;
        assert m.unlockGroup(m.tg,30,true)&&m.reserve();
        var press=new Press(m,()->true,30);
        try(var encoder=new Session.Encoder(m)){
            for(int i=0;i<count;i++){
                short[] samples=new short[16*m.interval()];
                for(int j=0;j<samples.length;j++){
                    double a=(i*samples.length+j)*2*Math.PI*153/16000;
                    samples[j]=(short)(5500*Math.sin(a)+2000*Math.sin(3*a)+1350*Math.sin(5*a));
                }
                byte[] bits=encoder.encode(samples);
                speech.add(bits);
                assert press.put(bits);
            }
            if(m.p25!=null)m.p25.drain(encoder.imbe,count,session::canFinishVoice);
            else{
                byte[] tail=encoder.encode(new short[16*m.interval()]);
                speech.add(tail);
                assert press.tail(tail,()->{},session::canFinishVoice);
            }
        }finally{m.endCall();m.releaseGroup();}
        var packets=new ArrayList<byte[]>();
        if(m.m17!=null){
            var remote=new M17("K1ABC",'D',"M17-M17",'C');
            int stream=0;
            for(int i=0;i<speech.size();i++){
                byte[] data=read();
                var frame=remote.parse(data,data.length);
                if(i==0)stream=frame.stream;
                assert frame.stream==stream&&stream!=0&&frame.caller.equals("N0ABC");
                assert frame.high&&frame.sequence==i&&frame.last==(i==speech.size()-1);
                assert Arrays.equals(frame.speech,speech.get(i));
                packets.add(remote.voice(321,i,frame.last,true,frame.speech));
            }
        }else if(m.ysf!=null){
            var remote=new Ysf("K1ABC");
            for(int i=0;i<speech.size()+2;i++){
                byte[] data=read();
                var frame=remote.parse(data,data.length);
                assert frame.caller.equals("N0ABC")&&frame.sequence==i;
                assert frame.type==(i==0?Ysf.HEADER:i>speech.size()?Ysf.END:Ysf.VOICE);
                if(frame.type==Ysf.VOICE)assert Arrays.equals(frame.voice,speech.get(i-1));
                packets.add(remote.packet(frame.type,i,frame.voice));
            }
        }else{
            var remote=new P25("K1ABC",2345678,12345);
            for(int i=0;i<count+P25Link.padding(count);i++){
                byte[] data=read();
                var frame=P25.parse(data,data.length);
                assert frame.type==0x62+i%18;
                if(i%18==3)assert frame.field==12345;
                if(i%18==4)assert frame.field==1234567;
                if(i<count)assert Arrays.equals(frame.voice,speech.get(i));
                else speech.add(frame.voice);
                packets.add(remote.packet(i,frame.voice));
            }
            assert Arrays.equals(read(),P25.end());
            packets.add(P25.end());
        }
        for(var packet:packets)send(packet);
        decoded(m,speech.size(),1,m.p25==null?"K1ABC":"2345678");
        System.out.println("PASS "+session.mode.label+" "+speech.size()+" voice blocks, native TX, decoded return, caller and replay");
        if(m.m17!=null){
            var second=new M17("W1XYZ",'D',"M17-M17",'C');
            try(var low=new Codec2(false,true)){
                for(int i=0;i<8;i++){
                    short[] samples=new short[640];
                    for(int j=0;j<640;j++)samples[j]=(short)(7000*Math.sin(2*Math.PI*185*(640*i+j)/16000));
                    send(second.voice(322,i,i==7,false,low.microphone(samples)));
                    Thread.sleep(40);
                }
            }
            decoded(m,8,2,"W1XYZ");
            System.out.println("PASS M17 3200 to 1600 caller change and isolated replay");
        }
    }
    void decoded(Master m,int count,long stream,String caller)throws Exception{
        long energy=0;
        for(int i=0;i<count;i++){
            var block=session.queue.poll(2,TimeUnit.SECONDS);
            assert block!=null:session.mode+" missing "+i+" of "+count;
            assert block.samples().length==8*m.interval()&&block.id()==stream;
            for(short sample:block.samples())energy+=(long)sample*sample;
        }
        // The final half-frame drains the speaker overlap only. It must
        // never extend the dry replay or appear on another mode.
        boolean filtered=m.p25!=null&&app.p25Noise;
        if(filtered){
            var tail=session.queue.poll(2,TimeUnit.SECONDS);
            assert tail!=null&&tail.id()==stream&&tail.samples().length==80;
        }
        assert energy>0&&session.drops==0&&session.queue.poll(150,TimeUnit.MILLISECONDS)==null;
        assert session.speaker.isEmpty()&&session.stream==stream;
        SwingUtilities.invokeAndWait(()->{
            assert session.latest!=null&&caller.equals(session.latest.caller()):session.latest;
            assert app.lastAudio!=null&&app.lastAudio.length==16*m.interval()*count;
        });
    }
    void check(QuickTune.Mode mode,String target)throws Exception{
        SwingUtilities.invokeAndWait(()->{
            var st=app.station;
            st.mode.setSelectedIndex(mode.ordinal());st.target.setText(target);
            st.call.setText("N0ABC");st.id.setText("1234567");st.listen.setSelected(false);
            session=new Session(app,false);
            try{session.link=st.create(session);}catch(Exception e){throw new RuntimeException(e);}
            app.session=session;
        });
        Master m=session.link;
        assert m.setupPath instanceof MacPath.Dial;
        var host=InetAddress.getByName("127.0.0.1");
        try(var local=new DatagramSocket(0,host);var socket=new SessionSocket(host,local.getLocalPort())){
            server=local;local.setSoTimeout(2000);m.socket=socket;
            byte[] hello=mode==M17?m.m17.radio.connect():mode==YSF?m.ysf.radio.poll():m.p25.radio.poll();
            byte[] bye=mode==M17?m.m17.radio.disconnect():mode==YSF?m.ysf.radio.unlink():m.p25.radio.unlink();
            var receiver=new FutureTask<Void>(()->{
                if(mode==M17)m.m17.receive(socket);
                else if(mode==YSF)m.ysf.receive(socket);
                else m.p25.receive(socket);
                return null;
            });
            Thread.ofPlatform().daemon().start(receiver);
            try{
                assert Arrays.equals(read(),hello);
                send(mode==M17?new byte[]{65,67,75,78}:hello);
                for(int i=0;i<200&&!session.online;i++)Thread.sleep(10);
                assert session.online&&m.connected;
                voice(m);
            }finally{
                m.disconnect();socket.wake();receiver.get(2,TimeUnit.SECONDS);
                SwingUtilities.invokeAndWait(()->app.session=null);
            }
            assert Arrays.equals(read(),bye)&&!m.connected;
        }
    }
    static void interruptedLookup(boolean cancel)throws Exception{
        var listener=new Loop();
        var ip=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,ip)){
            var m=new Master("N0ABC","REF001",'C',"127.0.0.1",peer.getLocalPort(),listener);
            var gateway=new java.util.concurrent.atomic.AtomicInteger(1);
            var lookup=new CountDownLatch(1);
            var release=new CountDownLatch(1);
            m.setupPath=new MacPath.Dial(()->new byte[]{1,(byte)gateway.get()},Master::now);
            m.resolver=name->{
                lookup.countDown();
                try{release.await(1,TimeUnit.SECONDS);}
                catch(InterruptedException ignored){Thread.currentThread().interrupt();}
                return new InetAddress[]{ip};
            };
            m.start();
            try{
                assert lookup.await(1,TimeUnit.SECONDS);
                gateway.set(2);
                if(cancel)m.disconnect();
                release.countDown();
                m.join(1500);
                assert !m.isAlive()&&!listener.online&&m.socket==null&&!m.reserve();
                assert cancel?listener.failure==null:m.displacedLogin&&RouteChange.retryable(listener.failure);
                peer.setSoTimeout(40);
                try{peer.receive(new DatagramPacket(new byte[128],128));throw new AssertionError("sent REF link after gateway replacement");}
                catch(SocketTimeoutException expected){}
            }finally{release.countDown();m.disconnect();m.join(1000);}
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacReflectorTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            interruptedLookup(false);interruptedLookup(true);
            System.out.println("PASS Mac REF gateway change during DNS and silent manual cancellation");
            var test=new MacReflectorTest();
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{test.app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
            });
            test.check(M17,"M17-M17 C");test.check(YSF,"23");test.check(QuickTune.Mode.P25,"12345");
            SwingUtilities.invokeAndWait(test.app::dispose);
            Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
