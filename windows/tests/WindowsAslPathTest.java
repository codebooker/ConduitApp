package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.util.*;

/** Run the Windows route snapshots through both shared IAX setup paths. */
public final class WindowsAslPathTest {
    static void workerCancellation()throws Exception{
        var a=InetAddress.getByName("192.0.2.1");
        var b=InetAddress.getByName("192.0.2.2");
        int count=0;
        for(String mode:List.of("Direct","Node","WT")){
            boolean node=mode.equals("Node");
            var order=node?List.of("lookup","register","connect"):List.of("lookup","connect");
            for(int step=0;step<=order.size();step++)for(boolean interrupt:new boolean[]{false,true}){
                var listener=new IaxLinkTest(true);
                listener.expectFailure=interrupt;
                var stages=new ArrayList<String>();
                var link=mode.equals("Direct")?listener.master.iax:IaxLinkTest.allStar(listener,node,a,b,stages::add);
                var caller=Thread.currentThread();
                int stop=step;
                var queries=new java.util.concurrent.atomic.AtomicInteger();
                java.util.function.Supplier<long[]> query=()->{
                    assert caller!=Thread.currentThread();
                    if(queries.getAndIncrement()==stop){
                        if(interrupt)caller.interrupt();
                        else link.owner.disconnect();
                    }
                    return new long[]{1,2,0};
                };
                link.currentNetwork=mode.equals("Direct")?
                    new SetupPath(()->new long[][]{query.get(),new long[0]}):new AslPath(address->query.get());
                var socket=new DatagramSocket((SocketAddress)null){
                    public void connect(SocketAddress target){stages.add("connect");}
                };
                try{
                    link.run(()->socket,s->{throw new AssertionError("Stale login");},
                        host->{stages.add("lookup");return new InetAddress[]{a,b};});
                }finally{assert Thread.interrupted()==interrupt;}
                assert stages.equals(order.subList(0,step)):mode+" "+step+" "+stages;
                assert socket.isClosed()&&!listener.online&&!link.canAdvance();
                assert interrupt?"IAX setup interrupted".equals(listener.problem):listener.problem==null;
                count++;
            }
        }
        System.out.println("PASS "+count+" Windows route worker cancellations during Direct, Node and WT setup");
    }
    static void directChanges()throws Exception{
        for(int family=0;family<2;family++)for(String stage:List.of("lookup","connect","stable")){
            long[][] routes={{1,2,0},{3,4,5}};
            var gateway=routes[family];
            var listener=new IaxLinkTest(true);
            listener.expectFailure=true;
            var link=listener.master.iax;
            link.currentNetwork=new SetupPath(()->new long[][]{routes[0].clone(),routes[1].clone()});
            var seen=new ArrayList<String>();
            var socket=new DatagramSocket((SocketAddress)null){
                public void connect(SocketAddress target){
                    seen.add("connect");
                    if(stage.equals("connect"))gateway[1]++;
                }
            };
            link.run(()->socket,s->{seen.add("login");link.owner.disconnect();},
                host->{
                    seen.add("lookup");
                    if(stage.equals("lookup"))gateway[1]++;
                    return new InetAddress[]{InetAddress.getByName("192.0.2.1")};
                });
            assert socket.isClosed();
            assert seen.getLast().equals(stage.equals("stable")?"login":stage):seen;
            if(!stage.equals("stable"))assert !link.canAdvance()&&"IAX node unavailable".equals(listener.problem);
        }
        System.out.println("PASS IAX Direct gateway changes during DNS and UDP setup, stable IPv4 and IPv6 defaults");
    }
    public static void main(String[] args)throws Exception{
        if(!WindowsAslPathTest.class.desiredAssertionStatus())throw new AssertionError();
        workerCancellation();directChanges();
        var first=InetAddress.getByName("192.0.2.1");
        var second=InetAddress.getByName("192.0.2.2");
        int count=0;
        for(boolean node:new boolean[]{true,false})
        for(String change:List.of("lookup","register","connect","stable")){
            if(!node&&change.equals("register"))continue;
            long[] network={1,2,0},peer={1,2,3};
            var path=new AslPath(address->address==null?network.clone():peer.clone());
            var listener=new IaxLinkTest(true);
            listener.expectFailure=true;
            var stages=new ArrayList<String>();
            var link=IaxLinkTest.allStar(listener,node,first,second,stage->{
                stages.add(stage);
                if(stage.equals("lookup")){
                    try{path.select(new InetSocketAddress(first,4569),new AslRoute.History());}
                    catch(IOException e){throw new AssertionError(e);}
                }
                if(stage.equals(change))peer[1]++;
            });
            link.currentNetwork=path;
            var socket=new DatagramSocket((SocketAddress)null){
                public void connect(SocketAddress address){
                    stages.add("connect");
                    if(change.equals("connect"))peer[2]++;
                }
            };
            link.run(()->socket,s->{stages.add("login");link.owner.disconnect();});
            assert socket.isClosed();
            if(change.equals("stable")){
                assert stages.getLast().equals("login")&&listener.problem==null;
            }else{
                assert stages.getLast().equals(change):stages;
                assert "AllStarLink network unavailable".equals(listener.problem)&&!link.canAdvance();
            }
            count++;
        }
        System.out.println("PASS "+count+" Windows Node and WT setup paths with simulated route changes and stable login");
    }
}
