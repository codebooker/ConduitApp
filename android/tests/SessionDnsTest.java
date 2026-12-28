package local.relay.voice;

import java.net.*;
import java.util.concurrent.*;

/** Cancel during DNS before any radio traffic. No directory downloads. */
public class SessionDnsTest implements Master.Listener {
    final CountDownLatch started=new CountDownLatch(1),retired=new CountDownLatch(1);
    public boolean listenOnly(){return true;}
    public void online(){throw new AssertionError();}
    public void failed(String why){throw new AssertionError(why);}
    public void audio(int source,byte[] data){throw new AssertionError();}
    public SessionDns sessionDns(){
        return new SessionDns((host,v4,answer)->{
            assert host.equals("stalled.invalid")&&!v4;
            started.countDown();
            return ()->{retired.countDown();answer.complete(new InetAddress[]{InetAddress.getLoopbackAddress()});};
        },5000);
    }
    void verify(Master owner)throws Exception{
        FutureTask<Void> worker=new FutureTask<>(()->{
            if(owner.p25!=null||owner.ysf!=null){
                // Use the same route after a synthetic directory lookup.
                try(ReflectorRoute r=ReflectorRoute.resolve(owner,"stalled.invalid",12345)){throw new AssertionError();}
                catch(UnknownHostException cancelled){assert owner.cancelled;}
            }else owner.run();
            return null;
        });
        new Thread(worker).start();
        assert started.await(2,TimeUnit.SECONDS):owner.getName();
        owner.disconnect();
        worker.get(1,TimeUnit.SECONDS);
        assert retired.getCount()==0&&!owner.connected&&!owner.enabled()&&owner.socket==null;
    }
    static void repairedLogin()throws Exception{
        InetAddress local=InetAddress.getByName("127.0.0.1");
        int[] requests={0};
        Loop peer=new Loop(){
            public boolean listenOnly(){return true;}
            public SessionDns sessionDns(){
                return new SessionDns((name,v4,result)->{
                    assert name.equals("master.invalid")&&!v4;
                    result.complete(++requests[0]==1?null:new InetAddress[]{local});
                    return ()->{};
                },3000);
            }
        };
        try(DatagramSocket socket=new DatagramSocket(0,local)){
            peer.s=socket;socket.setSoTimeout(2500);
            Master radio=new Master("N0ABC",1234567,"master.invalid",socket.getLocalPort(),91,"fixture".getBytes(),peer);
            try{
                radio.start();peer.recv(0);
                peer.send(2,"abcd".getBytes());peer.recv(3);
                peer.send(0,new byte[0]);byte[] subscription=peer.recv(0x901);
                peer.send(0x901,subscription);
                for(int i=0;i<100&&!peer.online;i++)Thread.sleep(10);
                assert peer.online&&radio.listenOnly&&!radio.enabled();
            }finally{radio.disconnect();radio.join(1500);}
            assert !radio.isAlive()&&peer.failure==null&&requests[0]==2;
        }
        System.out.println("PASS BrandMeister loopback login and subscription after transient DNS, single handshake and PTT locked");
    }
    static void echoDeadline()throws Exception{
        // Advance elapsed time through cleanup and the repaired answer.
        // Neither a delayed reply nor a renewed three-second budget may win.
        for(int firstMs:new int[]{2500,2800}){
            long[] now={0};
            int[] starts={0},closed={0};
            SessionDns resolver=new SessionDns((host,v4,answer)->{
                assert v4;
                if(++starts[0]==1)answer.complete(null);
                else{
                    now[0]=3_000_000_000L;
                    answer.complete(new InetAddress[]{InetAddress.getLoopbackAddress()});
                }
                return ()->{if(++closed[0]==1)now[0]=firstMs*1_000_000L;};
            },3000,()->now[0]);
            try{resolver.new EchoLookup().lookup("echo.invalid",true,()->true);throw new AssertionError();}
            catch(UnknownHostException expected){
                assert starts[0]==(firstMs==2500?2:1)&&closed[0]==starts[0];
            }
        }
        boolean[] active={true};
        SessionDns resolver=new SessionDns((name,v4,answer)->{
            assert active[0];
            answer.complete(null);
            return ()->active[0]=false;
        },3000);
        try{resolver.new EchoLookup().lookup("echo.invalid",false,()->active[0]);throw new AssertionError();}
        catch(java.io.InterruptedIOException expected){assert !active[0];}
        System.out.println("PASS EchoLink DNS retry keeps original deadline, retires both queries and honors cancellation");
    }
    static void temporaryFailure()throws Exception{
        repairedLogin();
        for(Destination.Network network:Destination.Network.values()){
            int[] requests={0},cleanup={0};
            SessionDns dns=new SessionDns((name,v4,answer)->{
                assert !v4&&name.equals("flaky.invalid")&&cleanup[0]==requests[0];
                answer.complete(++requests[0]==1?null:new InetAddress[]{InetAddress.getLoopbackAddress()});
                return ()->cleanup[0]++;
            },3000);
            SessionDnsTest listener=new SessionDnsTest(){public SessionDns sessionDns(){return dns;}};
            Master first=new Master("N0ABC",network==Destination.Network.BM?1234567:123456701,
                "flaky.invalid",52000,network.group(91),new byte[]{1},listener);
            assert first.resolver.resolve(first.host)[0].isLoopbackAddress();
            assert requests[0]==2&&cleanup[0]==2&&first.socket==null&&!first.connected;
            first.disconnect();
        }
        for(boolean fresh:new boolean[]{false,true}){
            int[] starts={0};
            SessionDns dns=new SessionDns((name,v4,answer)->{
                starts[0]++;answer.complete(null);return ()->{};
            },1500);
            try{dns.radio("failure.invalid",()->true,fresh);throw new AssertionError();}
            catch(UnknownHostException expected){assert starts[0]==(fresh?1:2);}
        }
        CountDownLatch retired=new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean active=new java.util.concurrent.atomic.AtomicBoolean(true);
        SessionDns dns=new SessionDns((name,v4,answer)->{
            assert retired.getCount()==1;
            answer.complete(null);return retired::countDown;
        },3000);
        FutureTask<Void> task=new FutureTask<>(()->{
            try{dns.radio("cancel.invalid",active::get,false);throw new AssertionError();}
            catch(java.io.InterruptedIOException expected){return null;}
        });
        new Thread(task).start();
        assert retired.await(1,TimeUnit.SECONDS);
        active.set(false);task.get(1,TimeUnit.SECONDS);
        int[] stalls={0};
        SessionDns shortBudget=new SessionDns((name,v4,answer)->{
            stalls[0]++;return ()->{};
        },50);
        try{shortBudget.radio("hang.invalid",()->true,false);throw new AssertionError();}
        catch(UnknownHostException expected){assert stalls[0]==1;}
        System.out.println("PASS bounded pre-login DNS repair on five DMR networks, fresh retry limit, cancellation and timeout");
    }
    static void suspended()throws Exception{
        long[] now={0};
        for(long elapsed:new long[]{749_999_999L,750_000_000L,18_000_000_000L}){
            now[0]=0;
            CompletableFuture<String> queued=new CompletableFuture<>(){
                @Override public String get(long timeout,TimeUnit unit){
                    now[0]=elapsed;
                    return "queued";
                }
            };
            String value=AslResolver.awaitUntil(queued,()->true,750_000_000L,()->now[0]);
            assert (elapsed<750_000_000L)=="queued".equals(value);
        }
        for(boolean fresh:new boolean[]{false,true}){
            now[0]=0;
            int[] count={0,0};
            SessionDns dns=new SessionDns((host,v4,result)->{
                count[0]++;
                result.complete(new InetAddress[]{InetAddress.getLoopbackAddress()});
                return ()->count[1]++;
            },3000,()->now[0]);
            int[] polls={0};
            try{
                dns.radio("suspended.invalid",()->{
                    if(++polls[0]==4)now[0]=3_000_000_000L;
                    return true;
                },fresh);
                throw new AssertionError("Expired DNS authorized login");
            }catch(UnknownHostException expected){
                assert count[0]==1&&count[1]==1;
            }
        }
        now[0]=0;
        SessionDns cleanup=new SessionDns((host,v4,result)->{
            result.complete(new InetAddress[]{InetAddress.getLoopbackAddress()});
            return ()->now[0]+=4_000_000_000L;
        },3000,()->now[0]);
        try{
            cleanup.lookup("sleep.invalid",true,()->true);
            throw new AssertionError("Stale address escaped resolver cleanup");
        }catch(UnknownHostException expected){}
        System.out.println("PASS queued DNS before, at and after suspend deadline, no expired retries, one cleanup");
    }
    public static void main(String[] args)throws Exception{
        suspended();
        echoDeadline();
        temporaryFailure();
        String host="stalled.invalid",station="N0ABC";
        for(Destination.Network network:Destination.Network.values()){
            SessionDnsTest t=new SessionDnsTest();
            t.verify(new Master(station,network==Destination.Network.BM?1234567:123456701,
                host,52000,network.group(91),new byte[]{1},t));
        }
        SessionDnsTest t=new SessionDnsTest();
        t.verify(new Master(station,"REF001",'C',host,20001,t));
        t=new SessionDnsTest();
        t.verify(new Master(station,new IaxNode(Destination.iaxCode("12345"),host,"test","12345","iaxrpt"),new byte[]{1},t));
        t=new SessionDnsTest();
        t.verify(new Master(station,new M17Hosts.Entry(new String[]{"M17-M17","C",host,"17000","US","Test"}),'C',t));
        t=new SessionDnsTest();
        t.verify(new Master(station,QuickTune.parse("YSF 23"),t));
        t=new SessionDnsTest();
        t.verify(new Master(station,1234567,QuickTune.parse("P25 12345"),t));
        System.out.println("PASS cancelled DNS and late results before media on five DMR networks, REF, IAX Direct, M17, YSF and P25 routes");
    }
}
