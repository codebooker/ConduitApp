package local.relay.voice;

import java.io.*;
import static local.relay.voice.TalkHold.Input.TID;

public final class ButtonReportsTest implements ButtonReports.Sink {
    final ButtonReports reports=new ButtonReports(0);
    final TalkHold hold=new TalkHold();
    boolean ready;
    int starts;
    public void connected(){ready=true;}
    public void key(boolean down,boolean allowed,long at){
        assert ready;
        if(!down)hold.release(TID);
        else if(allowed){starts++;hold.start(TID,at*1_000_000L,180);}
    }
    void send(String data,long now)throws IOException{
        var reader=new ByteArrayInputStream(data.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for(int n=0;n<data.length();n++)assert reports.poll(reader,now,10000+now,this);
    }
    void expectLoss(String data,long now)throws IOException{
        try{send(data,now);throw new AssertionError("Accepted "+data);}
        catch(IOException e){hold.cancel(TID);}
        assert !hold.live(now*1_000_000L)&&!hold.canDrain();
    }
    static ButtonReportsTest active()throws IOException{
        var t=new ButtonReportsTest();
        t.send("READY FF01\nKEY 1 9998\nKEY 0 9999\nKEY 1 10000\n",0);
        assert t.starts==1&&t.hold.live(0);
        return t;
    }
    static void frozenPipe()throws Exception{
        var t=new ButtonReportsTest();
        var child=new ProcessBuilder("/bin/sh","-c",
            "printf 'READY FF01\\nKEY 0 9999\\nKEY 1 10000\\nKEY 0 '; exec /bin/sleep 5").start();
        try(var stream=child.getInputStream()){
            long start=System.nanoTime();
            while(child.isAlive()){
                long ms=(System.nanoTime()-start)/1000000L;
                try{
                    if(!t.reports.poll(stream,ms,10000+ms,t))Thread.sleep(10);
                }catch(IOException timeout){
                    assert timeout.getMessage().startsWith("Button timeout")&&ms>=1000&&ms<2500;
                    assert child.isAlive()&&t.starts==1&&t.hold.live(System.nanoTime()-start);
                    t.hold.cancel(TID);
                    assert !t.hold.canDrain();
                    System.out.println("PASS Mac open process pipe with partial release, expired at "+ms+" ms");
                    return;
                }
            }
            throw new AssertionError("Reader blocked on frozen helper");
        }finally{child.destroyForcibly().waitFor();}
    }
    static void boundedReader()throws Exception{
        var input=new ByteArrayInputStream(new byte[128*1024]);
        var pipe=new Accessory.ButtonPipe(input);
        var worker=Thread.ofPlatform().daemon().start(pipe);
        long end=System.nanoTime()+1_000_000_000L;
        while(pipe.chunks.remainingCapacity()>0&&System.nanoTime()<end)Thread.sleep(2);
        assert pipe.chunks.size()==8&&input.available()>120*1024;
        worker.interrupt();worker.join(1000);
        assert !worker.isAlive()&&pipe.finished;
        // Split READY and key lines between reads and combine several reports.
        var data="READY FFE1\nKEY 0 9999\nKEY 1 10000\nPULSE 10000\nKEY 0 10000\n";
        var split=new ByteArrayInputStream(data.getBytes()){
            public synchronized int read(byte[] b,int off,int len){return super.read(b,off,Math.min(len,13));}
        };
        var t=new ButtonReportsTest();
        pipe=new Accessory.ButtonPipe(split);
        pipe.run();
        while(true){
            var chunk=pipe.chunks.remove();
            if(chunk==Accessory.ButtonPipe.END)break;
            while(chunk.available()>0)t.reports.poll(chunk,0,10000,t);
        }
        assert t.ready&&t.starts==1&&!t.hold.live(0)&&t.hold.canDrain();
        System.out.println("PASS Mac bounded pipe, retirement, split reports and normal drain");
    }
    static void helperClock()throws Exception{
        System.loadLibrary("relay");
        long before=Accessory.helperMillis();
        var proc=new ProcessBuilder("build/ConduitBluetooth","clock").start();
        try{
            assert proc.waitFor(5,java.util.concurrent.TimeUnit.SECONDS)&&proc.exitValue()==0;
            long after=Accessory.helperMillis();
            String line=proc.inputReader().readLine();
            assert line.startsWith("PULSE ");
            long stamp=Long.parseLong(line.substring(6));
            assert stamp>=before&&stamp<=after:"helper clock outside native interval";
        }finally{proc.destroyForcibly();}
        System.out.println("PASS native and Swift helper share continuous timestamps without starting Bluetooth");
    }
    static void tiedDown()throws Exception{
        for(String channel:new String[]{"FF01","FFE1"}){
            for(boolean previous:new boolean[]{false,true}){
                var t=new ButtonReportsTest();
                t.send("READY "+channel+"\nKEY 0 10001\n",1);
                if(previous)t.send("KEY 1 10002\n",2);
                int before=t.starts;
                t.send("KEY 0 10005\nPULSE 10005\nKEY 1 10005\n",8);
                assert t.starts==before&&!t.hold.live(8_000_000L):"tied down keyed "+channel;
                t.send("KEY 0 10004\nKEY 1 10007\nKEY 1 10008\n",10);
                assert t.starts==before:"repeat keyed "+channel;
                t.send("KEY 0 10011\nKEY 1 10012\nKEY 0 10012\n",12);
                assert t.starts==before+1&&!t.hold.live(12_000_000L)&&t.hold.canDrain();
                t.send("KEY 1 10012\nKEY 1 10013\n",14);
                assert t.starts==before+1:"repeated down after same-tick tap";
            }
        }
        System.out.println("PASS Mac tied release wins, stale neutral, repeats, fresh tap on both TID channels");
    }
    static void delayedDown()throws Exception{
        for(String channel:new String[]{"FF01","FFE1"}){
            for(boolean previous:new boolean[]{false,true}){
                var t=new ButtonReportsTest();
                t.send("READY "+channel+"\nKEY 0 10001\n",1);
                if(previous)t.send("KEY 1 10002\n",2);
                int before=t.starts;
                t.send("KEY 0 10006\nKEY 0 10003\nKEY 1 10004\n",8);
                assert t.starts==before&&!t.hold.live(8_000_000L):"old down keyed after newer release on "+channel;
                t.send("KEY 1 10010\n",10);
                assert t.starts==before+1&&t.hold.live(10_000_000L);
                t.send("KEY 0 10010\n",10);
                assert !t.hold.live(10_000_000L)&&t.hold.canDrain();
                t.send("KEY 1 10011\n",11);
                t.expectLoss("KEY 0 10009\n",12);
            }
        }
        System.out.println("PASS Mac FF01 and FFE1 stale down after newer release, fresh tap, reversed active release");
    }
    static void releaseOrder()throws Exception{
        for(int skew:new int[]{0,1,2,35,994}){
            var t=active();
            var input=new ByteArrayInputStream("KEY 0 10000\n".getBytes());
            while(input.available()>0)t.reports.poll(input,5,10005+skew,t);
            assert t.hold.canDrain()&&!t.hold.live(5000000L);
            t.send("KEY 1 10010\n",10);
            assert t.starts==2;
        }
        active().expectLoss("KEY 0 10000\n",1000);
        var reversed=active();
        reversed.send("KEY 1 10005\n",5);
        reversed.expectLoss("KEY 0 10004\n",10);
        active().expectLoss("KEY 0 9999\n",10);
        var t=active();
        t.send("PULSE 10035",5);
        var times=java.util.stream.LongStream.of(5,5,35,35,35).iterator();
        t.reports.poll(new ByteArrayInputStream(new byte[]{10}),times::nextLong,()->10035,t);
        assert t.reports.check(35)==1000&&!times.hasNext();
        t.send("KEY 0 10035",35);
        var ticks=new java.util.concurrent.atomic.AtomicLong(35);
        try{
            t.reports.poll(new ByteArrayInputStream(new byte[]{10}),ticks::getAndIncrement,()->10035,t);
            throw new AssertionError("Unstable clock accepted");
        }catch(IOException expected){assert ticks.get()==44;}
        System.out.println("PASS Mac delayed neutral, reversed reports, clock resampling and bounded failure");
    }
    public static void main(String[] args)throws Exception{
        helperClock();
        tiedDown();
        delayedDown();
        releaseOrder();
        boundedReader();
        frozenPipe();
        var t=active();
        t.send("KEY 0 ",10);
        var in=new PipedInputStream();
        try(var writer=new PipedOutputStream(in);var reader=in){
            assert !t.reports.poll(reader,999,10999,t);
            try{t.reports.poll(reader,1000,11000,t);throw new AssertionError();}
            catch(IOException expired){t.hold.cancel(TID);}
            assert !t.hold.canDrain()&&!t.hold.live(1000000000L);
        }
        active().expectLoss("PULSE 11000\n",1000);
        active().expectLoss("PULSE 9999\n",999);
        active().expectLoss("KEY 1 11000\n",100);
        active().expectLoss("KEY 2 10100\n",100);
        active().expectLoss("KEY 0 "+"x".repeat(193),50);
        t=active();
        for(int n=150;n<180000;n+=150)t.send("PULSE "+(10000+n)+"\n",n);
        assert t.starts==1&&t.hold.live(179999000000L);
        t.expectLoss("PULSE 190000\n",180000);
        t=active();
        t.send("KEY 0 10100\n",100);
        assert !t.hold.live(100000000L)&&t.hold.canDrain();
        assert !t.hold.startIfCurrent(TID,0,180,()->false)&&!t.hold.live(0);
        assert t.hold.startIfCurrent(TID,0,180,()->true)&&t.hold.live(0);
        System.out.println("PASS Mac partial release, 999/1000 ms helper timeout, stale reports, 180 second cap, release during reservation");
    }
}
