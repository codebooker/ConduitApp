package local.relay.voice;

import java.net.*;

final class MacPathTest implements Master.Listener {
    private long elapsed=100;
    public long suspendedMs(){return 0;}
    public long elapsedTimeMs(){return elapsed;}
    public void online(){}
    public void audio(int id,byte[] data){throw new AssertionError();}
    public void failed(String reason){throw new AssertionError(reason);}
    private void saturation(Master link,TalkHold hold,MacPath path,MacPath.Route local)throws Exception{
        var resume=new java.util.concurrent.CountDownLatch(1);
        var complete=new java.util.concurrent.CountDownLatch(2);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var blocked=(java.util.function.Supplier<MacPath.Route>)()->{
            calls.incrementAndGet();
            try{resume.await(5,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
            finally{complete.countDown();}
            return local;
        };
        try{
            for(int i=0;i<6;i++)path.check(link,hold,blocked);
            assert calls.get()==2&&path.paused()&&!link.freshAck();
        }finally{resume.countDown();}
        assert complete.await(1,java.util.concurrent.TimeUnit.SECONDS);
        assert path.check(link,hold,()->local)&&path.state==MacPath.State.WAITING&&calls.get()==2;
        elapsed++;
        link.acknowledge(Master.now());
        assert path.check(link,hold,()->local)&&!path.paused();
        assert path.check(link,hold,()->{elapsed+=500;return local;})&&path.state==MacPath.State.MISSING;
        assert !link.freshAck();
        System.out.println("PASS two blocked route workers, queue cleanup, recovery and slept query");
    }
    public static void main(String[] args)throws Exception{new MacPathTest().verify();}
    private void stalled(Master link,TalkHold hold,MacPath path,MacPath.Route local)throws Exception{
        var resume=new java.util.concurrent.CountDownLatch(1);
        var completed=new java.util.concurrent.CountDownLatch(1);
        var started=new java.util.concurrent.atomic.AtomicInteger();
        java.util.function.Supplier<MacPath.Route> blocked=()->{
            started.incrementAndGet();
            try{resume.await(2,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException e){throw new AssertionError(e);}
            finally{completed.countDown();}
            return null;
        };
        try{
            hold.start(TalkHold.Input.TID,System.nanoTime(),180);
            long before=System.nanoTime();
            javax.swing.SwingUtilities.invokeAndWait(()->{
                long start=System.nanoTime();
                boolean changed=path.check(link,hold,blocked);
                long ms=(System.nanoTime()-start)/1_000_000;
                System.out.println("Mac route stall on Swing "+ms+" ms");
                assert ms<400&&changed&&path.paused()&&!link.freshAck();
            });
            assert started.get()==1&&completed.getCount()==1;
            assert !hold.live(before)&&!hold.canDrain();
            assert path.check(link,hold,()->local)&&path.state==MacPath.State.WAITING;
            link.acknowledge(Master.now());
            assert !path.check(link,hold,()->local)&&path.paused();
            elapsed++;
            link.acknowledge(Master.now());
            assert path.check(link,hold,()->local)&&!path.paused();
            hold.start(TalkHold.Input.GLOBAL,System.nanoTime(),180);
            long generation=path.generation;
            resume.countDown();
            assert completed.await(1,java.util.concurrent.TimeUnit.SECONDS);
            assert !path.check(link,hold,()->local)&&generation==path.generation;
            assert hold.live(System.nanoTime())&&link.freshAck();
        }finally{resume.countDown();hold.stop();}
    }
    private void verify()throws Exception{
        var path=new MacPath();
        var hold=new TalkHold();
        var link=new Master("N0ABC",1234567,"127.0.0.1",62031,91,new byte[1],this);
        var local=MacPath.route(InetAddress.getByName("127.0.0.1"));
        assert local!=null&&local.source().isLoopbackAddress();
        var moved=new MacPath.Route(local.source(),local.index()+1);
        link.acknowledge(Master.now());
        assert !path.observe(link,hold,local,0)&&link.freshAck();
        hold.start(TalkHold.Input.TID,0,180);
        assert path.observe(link,hold,null,0)&&!hold.live(1)&&!hold.canDrain()&&!link.freshAck();
        elapsed+=75;
        link.acknowledge(Master.now());
        assert path.observe(link,hold,local,0)&&path.paused()&&!link.freshAck();
        link.acknowledge(Master.now());
        assert !path.observe(link,hold,local,0)&&path.paused();
        elapsed++;
        link.acknowledge(Master.now());
        assert path.observe(link,hold,local,0)&&!path.paused();
        assert path.observe(link,hold,moved,0)&&path.paused();
        elapsed++;
        link.acknowledge(Master.now());
        assert !path.observe(link,hold,moved,500)&&!link.freshAck();
        elapsed++;
        link.acknowledge(Master.now());
        assert path.observe(link,hold,moved,500)&&!path.paused();
        link.discardUnstarted();
        var address=InetAddress.getByName("127.0.0.1");
        try(var station=new DatagramSocket(0,address);var socket=new SessionSocket(address,station.getLocalPort())){
            var radio=new Master("N0ABC",1234567,"127.0.0.1",station.getLocalPort(),91,new byte[1],this);
            radio.socket=socket;radio.connected=true;
            radio.acknowledge(Master.now());
            var watch=new MacPath();
            assert !watch.check(radio,hold);
            assert radio.unlockGroup(91,30,true)&&radio.reserve();
            radio.releaseGroup();
            assert watch.observe(radio,hold,null,0);
            assert watch.check(radio,hold)&&watch.paused();
            radio.acknowledge(Master.now());
            assert radio.unlockGroup(91,30,true)&&!radio.reserve();
            elapsed++;
            radio.acknowledge(Master.now());
            assert watch.check(radio,hold)&&!watch.paused()&&radio.reserve();
            radio.releaseGroup();
            stalled(radio,hold,watch,local);
            saturation(radio,hold,watch,local);
            radio.discardUnstarted();
        }
        System.out.println("PASS Mac local route, TID release, delayed reply, return, move and sleep");
    }
}
