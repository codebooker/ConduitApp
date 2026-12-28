package local.relay.voice;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.*;
import java.util.Arrays;
import javax.sound.sampled.TargetDataLine;

/** Synthetic Windows input and a real loopback peer. No device capture or public traffic. */
public final class WindowsMicTest extends Loop {
    long now,route=1;
    boolean open=true;
    final TargetDataLine mic=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class[]{TargetDataLine.class},(p,method,args)->switch(method.getName()){
            case "isOpen"->open;
            case "available"->1920;
            case "read"->args[2];
            default->throw new AssertionError(method);
        });
    void packet()throws Exception{
        for(int capacity:new int[]{640,1280,1920,2560}){
            for(String scenario:new String[]{"fresh","expired","changed","released","closed"}){
                now=capacity/32;route=1;open=true;
                int[] filled={0};
                var line=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{TargetDataLine.class},(p,method,args)->switch(method.getName()){
                        case "isOpen"->open;
                        case "available"->capacity;
                        case "read"->{
                            int offset=(int)args[1],length=(int)args[2];
                            assert offset==filled[0]&&length<=capacity;
                            for(int i=0;i<length;i++)((byte[])args[0])[offset+i]=(byte)((offset+i)/640+1);
                            filled[0]+=length;
                            if(filled[0]==2560){
                                now=scenario.equals("expired")?500:499;
                                if(scenario.equals("changed"))route++;
                                if(scenario.equals("closed"))open=false;
                            }
                            yield length;
                        }
                        default->throw new AssertionError(method);
                    });
                try(var guard=new MicGuard(()->route,()->now)){
                    byte[] bytes=new byte[2560];
                    boolean complete=guard.read(line,bytes,0,bytes.length,640,()->!scenario.equals("released")||filled[0]==0);
                    if(scenario.equals("released")){assert !complete&&filled[0]==capacity;continue;}
                    assert complete&&scenario.equals("fresh"):scenario;
                    for(int i=0;i<bytes.length;i++)assert bytes[i]==i/640+1;
                    guard.sent();guard.beginTail();now=500;assert !guard.current();
                }catch(IOException failure){
                    String expected=switch(scenario){
                        case "expired"->"timed out";
                        case "changed"->"changed";
                        case "closed"->"disconnected";
                        default->throw failure;
                    };
                    assert failure.getMessage().contains(expected):failure;
                }
            }
        }
        System.out.println("PASS EchoLink 20/40/60/80 ms buffers, ordered PCM, 499/500 ms, release, removal and route change");
    }
    void paced()throws Exception{
        for(int ms:new int[]{20,40,60,80,100}){
            now=0;
            int size=ms*32;
            boolean[] empty={false};
            var line=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{TargetDataLine.class},(p,method,args)->switch(method.getName()){
                    case "isOpen"->true;
                    case "available"->{
                        if(empty[0]){empty[0]=false;now+=ms;yield 0;}
                        yield size;
                    }
                    case "read"->args[2];
                    default->throw new AssertionError(method);
                });
            byte[] data=new byte[size];
            try(var guard=new MicGuard(()->1,()->now)){
                for(int n=0;n<180000/ms;n++){
                    now+=ms;
                    assert guard.read(line,data,0,size,()->true);
                    guard.beforeSend();guard.sent();
                }
                for(int n=0;n<4;n++){
                    now+=300;
                    empty[0]=true;
                    assert guard.read(line,data,0,size,()->true);
                    guard.beforeSend();
                }
            }
        }
        System.out.println("PASS five 180 s paced microphone holds and confirmed empty buffer resets");
    }
    void backlog(Master m,boolean parrot)throws Exception{
        for(String model:new String[]{"full","bounded","overwrite"})for(int age:new int[]{499,500,501}){
            now=0;
            long[] read={0};
            var line=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{TargetDataLine.class},(p,method,args)->switch(method.getName()){
                    case "isOpen"->true;
                    case "available"->{
                        if(model.equals("overwrite"))read[0]=Math.max(read[0],now-180);
                        yield 32*(int)Math.min(model.equals("full")?1000:180,now-read[0]);
                    }
                    case "read"->{
                        assert (int)args[2]==1920;
                        read[0]+=60;
                        yield 1920;
                    }
                    default->throw new AssertionError(method);
                });
            // No overflow indicator distinguishes a capped FIFO from an
            // overwriting driver. Require a new press in either ambiguous case.
            for(boolean fresh:new boolean[]{false,true}){
                read[0]=now=0;
                m.acknowledge(Master.now());
                if(!parrot)assert m.reserve();
                int count=0;
                try(var guard=new MicGuard(()->1,()->now)){
                    var gate=new Press(m,()->true,10);
                    for(long stamp:fresh?new long[]{60}:new long[]{60,260,460,180+age}){
                        now=stamp;
                        assert guard.read(line,new byte[1920],0,1920,()->true);
                        byte[] voice=new byte[27];voice[0]=(byte)++count;
                        assert gate.put(voice,guard::verify);
                        guard.sent();
                    }
                }catch(IOException ex){
                    assert !fresh&&age>=500&&count==3&&ex.getMessage().contains("timed out"):ex;
                }finally{m.endCall();m.releaseGroup();}
                assert count==(fresh?1:age<500?4:3):model+" age "+age+" sent "+count;
                recv(0x911);
                for(int n=1;n<=count;n++)assert recv(0x920)[0]==n;
                recv(0x912);
            }
        }
        System.out.println("PASS "+(parrot?"Parrot":"group")+" full, bounded and overwriting microphone queues at 499/500/501 ms, END and fresh press");
    }
    void shortOpening()throws Exception{
        // The EchoLink opening is assembled from four 20 ms reads. Other
        // modes use one complete codec frame between 20 and 100 ms.
        for(int ms:new int[]{20,40,60,80,100}){
            int size=ms*32;
            for(int block:ms==80?new int[]{size,640}:new int[]{size}){
                int[] available={size-2},consumed={0};
                var hold=new TalkHold();
                var line=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class[]{TargetDataLine.class},(p,method,args)->switch(method.getName()){
                        case "isOpen"->true;
                        case "available"->{
                            if(available[0]<block)hold.release(TalkHold.Input.TID);
                            yield Math.min(available[0],block);
                        }
                        case "read"->{
                            int n=(int)args[2];
                            assert n<=available[0];
                            available[0]-=n;consumed[0]+=n;
                            yield n;
                        }
                        default->throw new AssertionError(method);
                    });
                for(boolean fresh:new boolean[]{false,true}){
                    now=ms;
                    if(fresh){available[0]=size;consumed[0]=0;}
                    hold.start(TalkHold.Input.TID,0,10);
                    try(var guard=new MicGuard(()->1,()->now)){
                        assert guard.read(line,new byte[size],0,size,block,()->hold.live(now*1_000_000))==fresh;
                        assert consumed[0]==(fresh?size:size-block);
                    }
                }
            }
        }
        System.out.println("PASS one sample short and immediate TID re-press for 20–100 ms openings including four-part EchoLink");
    }
    void earlyRelease(Master m,boolean parrot)throws Exception{
        for(String edge:new String[]{"isOpen","available","read","shortRead","emptyRead","postRead","959","960","finalCheck","499","500","501"}){
            m.acknowledge(Master.now());
            if(!parrot)assert m.reserve();
            now=60;
            boolean[] held={true};
            int[] calls={0},reads={0},polls={0};
            var line=(TargetDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{TargetDataLine.class},(p,method,args)->{
                    if(!held[0])calls[0]++;
                    String op=method.getName();
                    if(edge.equals(op)||edge.equals("postRead")&&reads[0]>0)held[0]=false;
                    return switch(op){
                        case "isOpen"->true;
                        case "available"->{
                            if(edge.equals("959")){
                                if(++polls[0]==2)held[0]=false;
                                yield 1918;
                            }
                            yield 1920;
                        }
                        case "read"->{
                            reads[0]++;
                            if(edge.equals("shortRead")||edge.equals("emptyRead")){
                                held[0]=false;
                                yield edge.equals("shortRead")?1918:0;
                            }
                            if(edge.equals("960"))held[0]=false;
                            yield args[2];
                        }
                        default->throw new AssertionError(method);
                    };
                });
            boolean accepted=false;
            byte[] data=new byte[27];data[0]=41;
            try(var guard=new MicGuard(()->1,()->now)){
                var gate=new Press(m,()->held[0]);
                if(guard.read(line,new byte[1920],0,1920,gate.live)){
                    accepted=gate.put(data,guard::verify,()->{
                        guard.checkTime();
                        if(edge.equals("finalCheck"))held[0]=false;
                        if(edge.startsWith("5")||edge.equals("499"))now=Long.parseLong(edge);
                    });
                }
            }catch(IOException e){
                assert (edge.equals("500")||edge.equals("501"))&&e.getMessage().contains("timed out"):e;
            }finally{m.endCall();m.releaseGroup();}
            assert calls[0]==0:edge+" queried driver after release "+calls[0];
            assert accepted==edge.equals("499"):edge;
            if(edge.equals("959"))assert reads[0]==0&&polls[0]==2;
            if(accepted){recv(0x911);assert Arrays.equals(data,recv(0x920));recv(0x912);}
            // Any unexpected first header or END will precede the distinct
            // voice payload on this immediate new press on the same socket.
            now=60;open=true;
            if(!parrot)assert m.reserve();
            try(var guard=new MicGuard(()->1,()->now)){
                var gate=new Press(m,()->true);
                assert guard.read(mic,new byte[1920],0,1920,gate.live);
                data[0]=42;
                assert gate.put(data,guard::verify,guard::checkTime);
                guard.sent();guard.beginTail();
                assert gate.tail(new byte[27],guard::verify,guard::current);
            }finally{m.endCall();m.releaseGroup();}
            try{
                recv(0x911);assert Arrays.equals(data,recv(0x920));
                assert Arrays.equals(new byte[27],recv(0x920));recv(0x912);
            }catch(AssertionError failure){throw new AssertionError("Unexpected packets after "+edge,failure);}
        }
        System.out.println("PASS "+(parrot?"Parrot":"group")+" release during driver queries and short/empty reads, 959/960 samples, final check, 499/500/501 ms, fresh press and tail");
    }
    void exercise(boolean parrot)throws Exception{
        var local=InetAddress.getByName("127.0.0.1");
        try(var sink=new DatagramSocket(0,local);var peer=new SessionSocket(local,sink.getLocalPort())){
            s=sink;s.setSoTimeout(1200);
            var m=new Master("N0ABC",1234567,"127.0.0.1",sink.getLocalPort(),parrot?9990:91,new byte[]{1},this,parrot);
            m.socket=peer;m.connected=true;m.acknowledge(Master.now());
            if(!parrot)assert m.unlockGroup(91,30,false);
            earlyRelease(m,parrot);
            backlog(m,parrot);
            for(String scenario:new String[]{"fresh","expired","replacement 499","replacement 500","replacement 550",
                    "closed","changed","closed after header","header 499","header 500","header 530"}){
                open=true;now=60;route=1;
                var guard=new MicGuard(()->route,()->now);
                var hold=new TalkHold();hold.start(TalkHold.Input.TID,0,10);
                var gate=new Press(m,()->hold.live(now*1_000_000),10);
                boolean replacement=scenario.startsWith("replacement ");
                boolean expectTail=scenario.equals("fresh")||scenario.equals("replacement 499");
                var voice=new byte[27];voice[0]=1;
                var tail=new byte[27];tail[0]=2;
                if(!parrot)assert m.reserve();
                boolean delayed=scenario.startsWith("header ");
                boolean headerOnly=scenario.equals("closed after header")||delayed&&!scenario.equals("header 499");
                try{
                    assert guard.read(mic,new byte[1920],0,1920,()->true);
                    assert gate.put(voice,()->{
                        if(m.transmitting()){
                            if(delayed)now=Long.parseLong(scenario.substring(7));
                            else if(headerOnly)open=false;
                        }
                        guard.verify();
                    });
                    guard.sent();
                    if(replacement){
                        now=450;
                        assert guard.read(mic,new byte[1920],0,1920,()->true);
                    }
                    hold.release(TalkHold.Input.TID);
                    if(replacement)assert !gate.put(voice,guard::verify)&&gate.count==1;
                    guard.beginTail();
                    guard.verify();
                    if(scenario.equals("closed"))open=false;
                    if(scenario.equals("changed"))route++;
                    now=replacement?Long.parseLong(scenario.substring(12)):switch(scenario){
                        case "fresh"->499;case "expired"->500;case "header 499"->550;default->100;};
                    assert gate.tail(tail,guard::verify,hold::canDrain);
                    assert expectTail:"Unexpected buffered voice on "+scenario;
                }catch(IOException ex){
                    assert ex.getMessage().contains(scenario.startsWith("closed")?"disconnected":
                        scenario.equals("changed")?"changed":"timed out"):ex;
                }finally{m.endCall();m.releaseGroup();}
                recv(0x911);
                if(!headerOnly)assert Arrays.equals(voice,recv(0x920));
                if(expectTail)assert Arrays.equals(tail,recv(0x920));
                recv(0x912);
            }
            System.out.println("PASS "+(parrot?"private Parrot":"group DMR")+" header and release at 499/500 ms, unsent replacement, closed and changed microphone");
        }
    }
    void p25()throws Exception{
        for(String scenario:new String[]{"fresh","closed","changed","expired"}){
            open=true;now=60;route=1;
            var m=new Master("N0ABC",1234567,Destination.p25Code("10200"),this);
            var packets=new java.util.ArrayList<byte[]>();
            m.p25.attach(packet->{
                packets.add(packet);
                if(packets.size()==2)switch(scenario){
                    case "closed"->open=false;
                    case "changed"->route++;
                    case "expired"->now=500;
                }
            });
            m.p25.linked();
            assert m.unlockGroup(m.tg,30,false)&&m.reserve();
            try(var codec=new Imbe(true);var guard=new MicGuard(()->route,()->now)){
                var gate=new Press(m,()->true,30);
                assert guard.read(mic,new byte[640],0,640,()->true);
                assert gate.put(codec.microphone(new short[320]),guard::verify);
                guard.sent();
                now=450;
                assert guard.read(mic,new byte[640],0,640,()->true);
                guard.beginTail();
                m.p25.drain(codec,gate.count,()->{
                    assert !Thread.holdsLock(m);
                    return guard.canPad();
                },guard::current);
            }finally{m.endCall();m.releaseGroup();}
            // Only a completed pair sends END. Cancellation must stop immediately.
            boolean complete=scenario.equals("fresh");
            assert packets.size()==(complete?19:2):scenario+" "+packets.size();
            assert Arrays.equals(packets.getLast(),P25.end())==complete;
        }
        System.out.println("PASS native P25 complete release and immediate cancellation on line loss, route change or timeout");
    }
    public static void main(String[] args)throws Exception{
        if(!WindowsMicTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        new WindowsMicTest().packet();
        new WindowsMicTest().paced();
        new WindowsMicTest().shortOpening();
        for(boolean parrot:new boolean[]{false,true})new WindowsMicTest().exercise(parrot);
        new WindowsMicTest().p25();
    }
}
