package local.relay.voice;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.*;
import javax.sound.sampled.TargetDataLine;

/** Synthetic microphone, real Press and DMR frames on loopback. */
public final class MacMicTest implements Master.Listener {
    public void online(){}
    public void audio(int id,byte[] data){throw new AssertionError();}
    public void failed(String reason){throw new AssertionError(reason);}
    private static final class Source {
        long now;
        int available=2,delay=320;
        boolean open=true;
        Runnable drained=()->{};
        java.util.function.BooleanSupplier closed=()->false;
        TargetDataLine line(){
            var type=TargetDataLine.class;
            return (TargetDataLine)Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},
                (proxy,method,args)->switch(method.getName()){
                    case "isOpen"->open&&!closed.getAsBoolean();
                    case "available"->{
                        int ready=available;
                        if(ready==0)drained.run();
                        yield ready;
                    }
                    case "read"->{
                        int n=(int)args[2];
                        assert n<=available;
                        now+=delay;delay=0;available=1920-n;
                        yield n;
                    }
                    default->throw new AssertionError(method);
                });
        }
    }
    private static void expect(DatagramSocket socket,int type)throws Exception{
        var packet=new DatagramPacket(new byte[256],256);
        socket.receive(packet);
        int got=ByteBuffer.wrap(packet.getData()).order(ByteOrder.LITTLE_ENDIAN).getShort(8);
        assert got==type:Integer.toHexString(got);
    }
    private void run(boolean parrot)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,local);var socket=new SessionSocket(local,peer.getLocalPort())){
            peer.setSoTimeout(500);
            var m=new Master("N0ABC",1234567,"127.0.0.1",peer.getLocalPort(),91,new byte[1],this,parrot);
            m.socket=socket;m.connected=true;m.acknowledge(Master.now());
            for(int delay:new int[]{180,210,179,0}){
                var source=new Source();
                var input=new MacMic(source.line(),()->source.now+(m.transmitting()?delay:0));
                var hold=new TalkHold();
                hold.start(TalkHold.Input.TID,System.nanoTime(),30);
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                var gate=new Press(m,()->hold.live(System.nanoTime()),30);
                byte[] pcm=new byte[1920],speech=new byte[27];
                assert input.read(pcm,gate.live);
                try{
                    assert input.put(gate,speech);
                    assert delay<180;
                    if(delay==0){
                        source.now=450;
                        source.available=1920;
                        assert input.read(pcm,gate.live);
                        hold.release(TalkHold.Input.TID);
                        assert !input.put(gate,speech);
                        assert input.canDrain();
                        source.now=500;
                    }else{
                        hold.release(TalkHold.Input.TID);
                        assert gate.tail(speech,input::verifyTail,()->hold.canDrain()&&input.freshTail());
                        source.now+=550;
                    }
                    assert !gate.tail(speech,input::verifyTail,()->hold.canDrain()&&input.freshTail());
                }catch(IOException expired){
                    assert delay>=180&&expired.getMessage().contains("timed out")&&gate.count==0;
                }finally{m.endCall();m.releaseGroup();}
                expect(peer,0x911);
                if(delay<180)expect(peer,0x920);
                if(delay==179)expect(peer,0x920);
                expect(peer,0x912);
            }
        }
    }
    private void queued(boolean parrot,int lag)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,local);var socket=new SessionSocket(local,peer.getLocalPort())){
            peer.setSoTimeout(500);
            var m=new Master("N0ABC",1234567,"127.0.0.1",peer.getLocalPort(),91,new byte[1],this,parrot);
            m.socket=socket;m.connected=true;m.acknowledge(Master.now());
            var source=new Source();
            source.delay=0;
            var input=new MacMic(source.line(),()->source.now);
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            var gate=new Press(m,()->true,30);
            int expected=lag<500?3:2;
            try{
                for(int i=0;i<3;i++){
                    // Each earlier write added 180 ms of unread PCM.
                    source.now=60+i*240;
                    source.available=(60+i*180)*32;
                    assert input.read(new byte[1920],gate.live);
                    if(i==2)source.now=120+lag;
                    assert input.put(gate,new byte[27]);
                }
                assert lag<500;
            }catch(IOException expired){
                assert lag>=500&&expired.getMessage().contains("timed out");
            }finally{m.endCall();m.releaseGroup();}
            assert gate.count==expected;
            expect(peer,0x911);
            for(int i=0;i<expected;i++)expect(peer,0x920);
            expect(peer,0x912);
        }
    }
    private void buffered(boolean parrot,int age,boolean capped)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,local);var socket=new SessionSocket(local,peer.getLocalPort())){
            peer.setSoTimeout(500);
            var m=new Master("N0ABC",1234567,"127.0.0.1",peer.getLocalPort(),91,new byte[1],this,parrot);
            m.socket=socket;m.connected=true;m.acknowledge(Master.now());
            var source=new Source();
            source.delay=0;
            var input=new MacMic(source.line(),()->source.now);
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            int expected=age<500?4:3;
            var gate=new Press(m,()->true,30);
            try{
                for(int at:new int[]{60,260,460,180+age}){
                    source.now=at;
                    int unread=at-gate.count*60;
                    source.available=32*(capped?Math.min(180,unread):unread);
                    assert input.read(new byte[1920],gate.live);
                    assert input.put(gate,new byte[27]);
                }
                assert age<500:"sent stale fourth packet at "+age+" ms, capped="+capped;
            }catch(IOException e){
                assert age>=500&&e.getMessage().contains("timed out"):e;
            }finally{m.endCall();m.releaseGroup();}
            assert gate.count==expected;
            expect(peer,0x911);
            for(int i=0;i<expected;i++)expect(peer,0x920);
            expect(peer,0x912);
            // A new hold has its own clock, even on the same connection.
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            source.available=1920;
            var next=new MacMic(source.line(),()->source.now);
            assert next.read(new byte[1920],()->true);
            assert next.put(new Press(m,()->true,30),new byte[27]);
            m.endCall();m.releaseGroup();
            expect(peer,0x911);expect(peer,0x920);expect(peer,0x912);
        }
    }
    private static void pacedAndOverflow()throws Exception{
        for(int ms:new int[]{20,40,60,80,100}){
            var source=new Source();
            source.delay=0;
            var mic=new MacMic(source.line(),()->source.now);
            byte[] frame=new byte[ms*32];
            long lastRead=0;
            for(int time=ms;time<=180000;time+=ms){
                source.now=time+(time/ms%100==50?350:0);
                source.now=Math.max(source.now,lastRead);
                source.available=32*(int)Math.min(180,source.now-time+ms);
                assert mic.read(frame,()->true);
                mic.verify();
                lastRead=source.now;
            }
        }
        // A drop-oldest driver overflows repeatedly. Each time it retains
        // only the latest 180 ms, then reports a drain before resuming.
        var source=new Source();
        source.delay=0;
        var mic=new MacMic(source.line(),()->source.now);
        var frame=new byte[1920];
        source.drained=()->{source.now+=60;source.available=1920;};
        for(int cycle=0;cycle<3;cycle++){
            source.now+=400;
            for(int left:new int[]{180,120,60}){
                source.available=left*32;
                assert mic.read(frame,()->true);
                mic.verify();
            }
            assert source.available==0;
            assert mic.read(frame,()->true);
            mic.verify();
        }
        System.out.println("PASS Mac five paced 180 s holds, 350 ms stalls and drop-oldest recovery after drain");
    }
    private static void releasedDuringQuery(String operation)throws Exception{
        var held=new java.util.concurrent.atomic.AtomicBoolean(true);
        var type=TargetDataLine.class;
        var line=(TargetDataLine)Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},
            (proxy,method,args)->{
                if(!held.get())throw new AssertionError("driver queried after release: "+method);
                if(method.getName().equals(operation))held.set(false);
                return switch(method.getName()){
                    case "isOpen"->true;
                    case "available"->1920;
                    default->throw new AssertionError("driver called after release during "+operation+": "+method);
                };
            });
        assert !new MacMic(line,()->0).read(new byte[1920],held::get);
    }
    private void releasedDuringRead(boolean parrot)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,local);var socket=new SessionSocket(local,peer.getLocalPort())){
            peer.setSoTimeout(500);
            var m=new Master("N0ABC",1234567,"127.0.0.1",peer.getLocalPort(),91,new byte[1],this,parrot);
            m.socket=socket;m.connected=true;m.acknowledge(Master.now());
            for(int returned:new int[]{1920,1918,0}){
                var hold=new TalkHold();
                hold.start(TalkHold.Input.TID,System.nanoTime(),30);
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                var gate=new Press(m,()->hold.live(System.nanoTime()),30);
                var type=TargetDataLine.class;
                var line=(TargetDataLine)Proxy.newProxyInstance(type.getClassLoader(),new Class[]{type},
                    (proxy,method,args)->{
                        if(!gate.live.getAsBoolean())throw new AssertionError("driver queried after read release: "+method);
                        return switch(method.getName()){
                            case "isOpen"->true;
                            case "available"->1920;
                            case "read"->{hold.release(TalkHold.Input.TID);yield returned;}
                            default->throw new AssertionError(method);
                        };
                    });
                var mic=new MacMic(line,()->0);
                assert !mic.read(new byte[1920],gate.live);
                assert !gate.live.getAsBoolean()&&!mic.canDrain()&&!m.transmitting();
                m.endCall();m.releaseGroup();
                // A stale header or END would precede the next press on this socket.
                if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
                var source=new Source();
                source.available=1920;source.delay=0;
                var fresh=new MacMic(source.line(),()->0);
                assert fresh.read(new byte[1920],()->true);
                assert fresh.put(new Press(m,()->true,30),new byte[27]);
                m.endCall();m.releaseGroup();
                expect(peer,0x911);expect(peer,0x920);expect(peer,0x912);
            }
        }
    }
    private void closeLine(boolean parrot,boolean duringHeader)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var peer=new DatagramSocket(0,local);var socket=new SessionSocket(local,peer.getLocalPort())){
            peer.setSoTimeout(500);
            var m=new Master("N0ABC",1234567,"127.0.0.1",peer.getLocalPort(),91,new byte[1],this,parrot);
            m.socket=socket;m.connected=true;m.acknowledge(Master.now());
            var source=new Source();
            if(duringHeader)source.closed=m::transmitting;
            var input=new MacMic(source.line(),()->source.now);
            if(!parrot)assert m.unlockGroup(91,30,true)&&m.reserve();
            var gate=new Press(m,()->true,30);
            assert input.read(new byte[1920],gate.live);
            byte[] speech=new byte[27];
            try{
                assert input.put(gate,speech);
                assert !duringHeader&&input.canDrain();
                // The same line closes after the initial check but before the write.
                assert !gate.tail(speech,()->source.open=false,input::canDrain);
            }catch(IOException e){
                assert duringHeader&&gate.count==0&&e.getMessage().contains("disconnected");
            }finally{m.endCall();m.releaseGroup();}
            expect(peer,0x911);
            if(!duringHeader)expect(peer,0x920);
            expect(peer,0x912);
        }
    }
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        var test=new MacMicTest();
        test.run(false);test.run(true);
        for(boolean parrot:new boolean[]{false,true}){
            for(int lag:new int[]{499,500,501})test.queued(parrot,lag);
            for(boolean capped:new boolean[]{false,true})for(int age:new int[]{499,500,501})
                test.buffered(parrot,age,capped);
            test.releasedDuringRead(parrot);
            test.closeLine(parrot,true);
            test.closeLine(parrot,false);
        }
        System.out.println("PASS Mac unchanged microphone closed during header or before drain, group and private echo");
        System.out.println("PASS Mac cumulative mic delay at 499/500/501 ms for group and Parrot");
        System.out.println("PASS Mac 12 exposed and capped FIFO cases, END and fresh press");
        pacedAndOverflow();
        releasedDuringQuery("available");
        releasedDuringQuery("isOpen");
        System.out.println("PASS Mac key-up inside status, availability and full, short or empty reads, no further capture queries and clean group and Parrot re-key");
        for(int backlog:new int[]{0,16000,1920}){
            var source=new Source();
            source.available=backlog;
            var mic=new MacMic(source.line(),()->source.now);
            if(backlog==0)source.now=500;
            if(backlog==1920)source.open=false;
            try{mic.read(new byte[1920],()->true);throw new AssertionError();}
            catch(IOException expected){assert expected.getMessage().contains(source.open?"timed out":"disconnected");}
        }
        var source=new Source();
        source.available=0;
        var realClock=new MacMic(source.line());
        assert !realClock.read(new byte[1920],()->false);
        System.out.println("PASS Mac group and private echo 499/500 ms, 530 ms stalled header, release, unsent replacement, overdue drain, backlog and disconnect");
    }
}
