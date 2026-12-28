package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

class AslResolverTest implements AslResolver.Records {
    final List<String> steps=new ArrayList<>();
    final InetAddress good;
    boolean active=true,offline,noIP,privateOnly,retry,noMatch;
    int cancelAfter;
    byte[] override;
    List<InetAddress> pool;
    AslResolverTest()throws Exception{good=InetAddress.getByName("192.0.2.4");}
    void step(String stage){
        steps.add(stage);
        if(steps.size()==cancelAfter)active=false;
    }
    public byte[] service(String n,boolean fresh,BooleanSupplier running)throws IOException{
        step(fresh?"SRV2":"SRV");
        if(override!=null)return override;
        if(offline||retry&&!fresh)return null;
        return AslRouteTest.response(4575,22);
    }
    public List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running){
        step(fresh?"A2":"A");
        assert host.equals("12345.nodes.allstarlink.org");
        if(pool!=null)return pool;
        if(noIP||retry&&!fresh)return Collections.emptyList();
        return privateOnly?List.of(InetAddress.getLoopbackAddress()):List.of(good);
    }
    public InetSocketAddress directory(String node,InetAddress[] ips,boolean fresh,BooleanSupplier running)throws IOException{
        step(fresh?"stats2":"stats");
        assert node.equals("12345")&&ips.length==1&&ips[0].equals(good);
        if(noMatch)throw new IOException("AllStarLink directory could not verify node");
        return new InetSocketAddress(good,fresh?4578:4568);
    }
    void run(int port,String expected){
        try{
            InetSocketAddress result=AslResolver.resolve("12345",()->active,this);
            assert port!=0&&result.getAddress().equals(good)&&result.getPort()==port;
        }catch(IOException error){assert port==0:error;}
        assert String.join(" ",steps).equals(expected):steps;
    }
    static byte[] remote()throws Exception{
        byte[] normal=AslRouteTest.response(4569,22);
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();
        buffer.write(normal,0,normal.length-10);
        DataOutputStream out=new DataOutputStream(buffer);
        out.writeShort(25);out.writeShort(10);out.writeShort(10);out.writeShort(4569);
        out.writeByte(5);out.writeBytes("12345");out.writeByte(10);out.writeBytes("remotebase");out.writeShort(0xc01c);
        return buffer.toByteArray();
    }
    static void alternatives()throws Exception{
        AslResolverTest t=new AslResolverTest();
        byte[] dns=AslRouteTest.response(4570,22);
        int length=dns.length;
        dns[length-7]=40;
        t.override=Arrays.copyOf(dns,length+40);
        t.override[7]=3;
        byte[] primary=AslRouteTest.response(4569,22);
        for(int offset:new int[]{length,length+20})
            System.arraycopy(primary,length-20,t.override,offset,20);
        assert AslRoute.services("12345",t.override).equals(List.of(4569,4570));
        InetAddress second=InetAddress.getByName("192.0.2.5");
        t.pool=List.of(InetAddress.getLoopbackAddress(),t.good,t.good,second);
        AslRoute.History history=new AslRoute.History();
        for(int i=0;i<5;i++){
            InetSocketAddress route=AslResolver.resolve("12345",()->true,t,history);
            assert route.getAddress().equals(i%2==0?t.good:second):route;
            assert route.getPort()==(i%4<2?4569:4570):route;
            history.tried(route);
        }
        // More addresses than the login budget. Both ports have the same priority.
        t.override[length-7]=10;
        t.pool=List.of(t.good,second,InetAddress.getByName("192.0.2.6"),InetAddress.getByName("192.0.2.7"));
        history=new AslRoute.History();
        for(int i=0;i<3;i++){
            InetSocketAddress next=AslResolver.resolve("12345",()->true,t,history);
            assert next.getPort()==(i==1?4569:4570):next;
            assert next.getAddress().equals(i==2?second:t.good):next;
            history.tried(next);
            if(i<2)assert history.hasAlternative();
            else assert !history.hasAlternative();
        }
        history.answered();
        InetAddress fresh=InetAddress.getByAddress("verified.invalid",second.getAddress());
        for(String change:List.of("same","removed","demoted")){
            // Reverse the fresh equal-priority ordering. The last duplicate
            // record offers 4569 at worse priority and must have no effect.
            System.arraycopy(primary,length-20,t.override,length-20,20);
            System.arraycopy(dns,length-20,t.override,length,20);
            t.override[length+13]=(byte)(change.equals("demoted")?20:10);
            t.override[length+33]=40;
            t.pool=change.equals("removed")?List.of(t.good):List.of(t.good,fresh);
            AslRoute.History reconnect=new AslRoute.History();
            reconnect.inherit(history);
            InetSocketAddress next=AslResolver.resolve("12345",()->true,t,reconnect);
            assert next.getPort()==(change.equals("same")?4570:4569):next;
            assert next.getAddress()==(change.equals("same")?fresh:t.good):next;
        }
        System.out.println("PASS ASL equal-priority port rotation, three-attempt limit, fresh recovery and demotion");
        t.pool=List.of(second);
        t.override=AslRouteTest.response(4900,22);
        assert AslResolver.resolve("12345",()->true,t,history).equals(new InetSocketAddress(second,4900));
        t.override=dns;
        t.override[length-1]=12;
        try{AslResolver.resolve("12345",()->true,t,history);throw new AssertionError();}
        catch(IOException expected){assert expected.getMessage().contains("Invalid");}
        assert !t.steps.contains("stats");
        System.out.println("PASS ASL retry order across priorities and addresses, duplicate records, changed answers and invalid targets");
    }
    static void addressBudget()throws Exception{
        AslResolverTest t=new AslResolverTest();
        byte[] dns=AslRouteTest.response(4569,22);
        int length=dns.length;
        t.override=Arrays.copyOf(dns,length+40);
        t.override[7]=3;
        for(int i=1;i<=2;i++)
            System.arraycopy(AslRouteTest.response(4569+i,22),length-20,t.override,length+(i-1)*20,20);
        InetAddress other=InetAddress.getByName("192.0.2.8");
        for(boolean single:new boolean[]{false,true})for(boolean demoted:new boolean[]{false,true}){
            t.override[length+33]=(byte)(demoted?20:10);
            t.pool=List.of(t.good,t.good,InetAddress.getLoopbackAddress(),other);
            AslRoute.History previous=null;
            for(int i=0;i<3;i++){
                AslRoute.History current=new AslRoute.History();
                if(previous!=null){current.inherit(previous);current.requireNew();}
                if(single&&i==2)t.pool=List.of(t.good,InetAddress.getLoopbackAddress());
                InetSocketAddress next=AslResolver.resolve("12345",()->true,t,current);
                boolean different=i==2&&!single;
                assert next.getAddress().equals(different?other:t.good):"same host budget "+next;
                assert next.getPort()==(different&&demoted?4569:4569+i):next;
                current.tried(next);
                assert current.hasAlternative()==(i<2);
                previous=current;
            }
        }
        System.out.println("PASS ASL final attempt rotates IP and port, preserves priority and skips retired addresses");
    }
    static void recoveryOrder()throws Exception{
        AslResolverTest t=new AslResolverTest();
        InetAddress prior=InetAddress.getByName("192.0.2.5");
        InetAddress advertised=InetAddress.getByAddress("current.invalid",prior.getAddress());
        AslRoute.History linked=new AslRoute.History();
        linked.tried(new InetSocketAddress(t.good,4575));
        linked.tried(new InetSocketAddress(prior,4575));
        linked.answered();
        for(String path:List.of("same","removed","changedPort","directory","private")){
            t.steps.clear();t.offline=path.equals("directory");
            t.override=path.equals("changedPort")?AslRouteTest.response(4580,22):null;
            t.pool=path.equals("removed")||t.offline?List.of(t.good):
                path.equals("private")?List.of(InetAddress.getLoopbackAddress()):List.of(t.good,t.good,advertised);
            AslRoute.History next=new AslRoute.History();
            next.inherit(linked);
            InetSocketAddress result;
            try{
                result=AslResolver.resolve("12345",()->true,t,next);
                assert !path.equals("private");
            }catch(IOException denied){
                assert path.equals("private")&&denied.getMessage().equals("AllStarLink address unavailable");
                continue;
            }
            assert t.steps.equals(t.offline?List.of("SRV2","SRV2","A2","stats2"):List.of("SRV2","A2"));
            assert result.getAddress()==(path.equals("same")?advertised:t.good):path;
            assert result.getPort()==(t.offline?4578:path.equals("changedPort")?4580:4575);
            if(path.equals("same")){
                next.tried(result);
                AslRoute.History retry=new AslRoute.History();retry.inherit(next);
                assert AslResolver.resolve("12345",()->true,t,retry).getAddress().equals(t.good);
            }
        }
        System.out.println("PASS ASL recovery uses fresh address objects, respects directory and port changes, skips retired and private addresses");
    }
    static void mismatches()throws Exception{
        class Changing extends AslResolverTest {
            final InetAddress stale=InetAddress.getByName("192.0.2.5");
            boolean staleDns,conflict,blocked;
            Changing()throws Exception{offline=true;}
            public List<InetAddress> addresses(String name,boolean fresh,BooleanSupplier running){
                step(fresh?"A2":"A");
                if(fresh&&blocked)return List.of(InetAddress.getLoopbackAddress());
                return List.of(!fresh&&staleDns?stale:good);
            }
            public InetSocketAddress directory(String node,InetAddress[] ips,boolean fresh,BooleanSupplier running)throws IOException{
                step(fresh?"stats2":"stats");
                InetAddress advertised=conflict||(!fresh&&!staleDns)?stale:good;
                if(!Arrays.asList(ips).contains(advertised))throw new AslResolver.AddressMismatch();
                return new InetSocketAddress(advertised,fresh?4578:4568);
            }
        }
        String both="SRV SRV2 A stats A2 SRV2 stats2";
        new Changing().run(4578,both);
        Changing published=new Changing(){
            public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
                if(!steps.contains("A2"))return super.service(node,fresh,running);
                assert fresh;
                step("SRV2");
                return AslRouteTest.response(4588,22);
            }
        };
        published.staleDns=true;
        published.run(4588,"SRV SRV2 A stats A2 SRV2");
        Changing t=new Changing();t.staleDns=true;t.run(4578,both);
        t=new Changing();t.conflict=true;t.run(0,both);
        t=new Changing();t.blocked=true;t.run(0,"SRV SRV2 A stats A2");
        for(int i=4;i<=7;i++){
            t=new Changing();t.cancelAfter=i;t.run(0,String.join(" ",Arrays.copyOf(both.split(" "),i)));
        }
        t=new Changing();t.conflict=true;
        AslRoute.History history=new AslRoute.History();
        history.tried(new InetSocketAddress(t.good,4568));
        try{AslResolver.resolve("12345",()->true,t,history);throw new AssertionError();}
        catch(AslResolver.AddressMismatch expected){assert t.steps.equals(List.of("SRV2","SRV2","A2","stats2"));}
        AslResolverTest empty=new AslResolverTest();empty.offline=empty.retry=true;
        empty.run(4578,"SRV SRV2 A A2 SRV2 stats2");
        System.out.println("PASS ASL refreshes conflicting public addresses once and respects cancellation and recovery");
    }
    static void silentSingle()throws Exception{
        for(boolean node:new boolean[]{false,true})for(boolean directory:new boolean[]{false,true})
            for(boolean moved:new boolean[]{false,true})for(boolean timeout:new boolean[]{false,true}){
            class Source extends AslResolverTest implements NodeLease.Registry,AslRoute.Access,Master.Listener {
                int issued,connections,failures;
                Source()throws Exception{offline=directory;}
                public String number(){return "99881";}
                public boolean listenOnly(){return true;}
                public void audio(int id,byte[] frame){throw new AssertionError();}
                public void online(){throw new AssertionError();}
                public void failed(String why){failures++;}
                public byte[] service(String n,boolean fresh,BooleanSupplier active)throws IOException{
                    step(fresh?"SRV2":"SRV");
                    return offline?null:AslRouteTest.response(fresh&&moved?4588:4568,22);
                }
                public InetSocketAddress directory(String n,InetAddress[] ips,boolean fresh,BooleanSupplier active){
                    step(fresh?"stats2":"stats");
                    return new InetSocketAddress(good,fresh&&moved?4588:4568);
                }
                public InetSocketAddress resolve(String n,BooleanSupplier active){throw new AssertionError();}
                public InetSocketAddress resolve(String n,BooleanSupplier active,AslRoute.History history)throws IOException{
                    return AslResolver.resolve(n,active,this,history);
                }
                public int register(String call,BooleanSupplier active){issued++;return 120;}
                public AslRoute open(String call,String n,BooleanSupplier active){throw new AssertionError();}
                public AslRoute open(String call,String n,BooleanSupplier active,AslRoute.History history)throws IOException{
                    InetSocketAddress target=resolve(n,active,history);
                    return new AslRoute(target.getAddress(),target.getPort(),
                        Integer.toString(++issued).repeat(64).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                }
                void attempt(Master client){
                    client.iax.run(()->new DatagramSocket((SocketAddress)null){
                        public void connect(SocketAddress destination){
                            assert destination.equals(new InetSocketAddress(good,connections==0?4568:4588));
                            connections++;
                        }
                    },socket->{
                        if(timeout)throw new IOException("IAX node did not answer");
                        throw new PortUnreachableException();
                    });
                    assert !client.connected&&!client.reserve();
                }
            }
            Source source=new Source();
            IaxNode config=node?new IaxNode(Destination.nodeCode("12345"),(NodeLease.Registry)source):
                new IaxNode(Destination.aslCode("12345"),(AslRoute.Access)source);
            Master first=new Master("N0ABC",config,null,source);
            source.attempt(first);
            assert first.iax.canAdvance()&&!first.iax.history.hasAlternative():"silent singleton "+source.steps;
            Master retry=new Master("N0ABC",config,null,source);
            retry.iax.recoverFrom(first);retry.iax.advanceFrom(first.iax);
            source.attempt(retry);
            assert !retry.iax.canAdvance()&&source.failures==2;
            assert source.connections==(moved?2:1)&&source.issued==source.connections;
        }
        System.out.println("PASS 16 ASL WT and Node silent single routes, DNS and directory refresh, login only on changed endpoint");
    }
    static void partialMovement()throws Exception{
        InetAddress moved=InetAddress.getByName("192.0.2.45");
        for(boolean missingPort:new boolean[]{false,true}){
            class Moving extends AslResolverTest {
                boolean malformed,withdrawn;
                Moving()throws Exception{}
                public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
                    step(fresh?"SRV2":"SRV");
                    if(!fresh&&missingPort||fresh&&withdrawn)return null;
                    if(fresh&&malformed)return new byte[]{0};
                    return AslRouteTest.response(fresh?4579:4569,22);
                }
                public List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running){
                    step(fresh?"A2":"A");
                    if(!fresh&&!missingPort)return List.of();
                    return List.of(fresh?moved:good);
                }
                public InetSocketAddress directory(String node,InetAddress[] ips,boolean fresh,BooleanSupplier running){
                    assert fresh&&ips.length==1&&ips[0].equals(moved);
                    step("stats2");return new InetSocketAddress(moved,4578);
                }
            }
            Moving t=new Moving();
            InetSocketAddress route=AslResolver.resolve("12345",()->true,t);
            assert route.equals(new InetSocketAddress(moved,4579)):route+" "+t.steps;
            assert t.steps.equals(missingPort?List.of("SRV","SRV2","A2"):List.of("SRV","A","A2","SRV2")):t.steps;
            for(int i=1;i<=t.steps.size();i++){
                Moving cancel=new Moving();cancel.cancelAfter=i;
                try{AslResolver.resolve("12345",()->cancel.active,cancel);throw new AssertionError();}
                catch(IOException expected){assert cancel.steps.equals(t.steps.subList(0,i));}
            }
            Moving bad=new Moving();bad.malformed=true;
            try{AslResolver.resolve("12345",()->true,bad);throw new AssertionError();}
            catch(IOException expected){assert expected.getMessage().equals("Invalid AllStarLink DNS response");}
            if(!missingPort){
                Moving withdrawn=new Moving();withdrawn.withdrawn=true;
                assert AslResolver.resolve("12345",()->true,withdrawn).equals(new InetSocketAddress(moved,4578));
                assert withdrawn.steps.equals(List.of("SRV","A","A2","SRV2","stats2"));
            }
        }
        System.out.println("PASS ASL partial DNS refresh, moved IP and port, cancellation, malformed answer and verified directory fallback");
    }
    static void movement()throws Exception{
        for(boolean manual:new boolean[]{false,true}){
            AslResolverTest t=new AslResolverTest(){
                public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
                    step(fresh?"SRV2":"SRV");
                    return AslRouteTest.response(fresh?4579:4569,22);
                }
                public List<InetAddress> addresses(String name,boolean fresh,BooleanSupplier running){
                    step(fresh?"A2":"A");return List.of(fresh?pool.get(0):good);
                }
            };
            t.pool=List.of(InetAddress.getByName("192.0.2.17"));
            AslRoute.History initial=new AslRoute.History(),next=new AslRoute.History();
            InetSocketAddress old=AslResolver.resolve("12345",()->true,t,initial);
            assert old.equals(new InetSocketAddress(t.good,4569));
            if(manual)initial.tried(old);
            next.inherit(initial);
            if(manual)next.requireNew();
            InetSocketAddress current=AslResolver.resolve("12345",()->true,t,next);
            assert current.equals(new InetSocketAddress(t.pool.get(0),4579)):current;
            assert t.steps.equals(List.of("SRV","A","SRV2","A2")):t.steps;
        }
        AslResolverTest fallback=new AslResolverTest();
        fallback.offline=true;
        AslRoute.History first=new AslRoute.History(),retry=new AslRoute.History();
        InetSocketAddress old=AslResolver.resolve("12345",()->true,fallback,first);
        first.tried(old);
        retry.inherit(first);
        retry.requireNew();
        assert AslResolver.resolve("12345",()->true,fallback,retry).getPort()==4578;
        assert fallback.steps.equals(List.of("SRV","SRV2","A","stats","SRV2","SRV2","A2","stats2")):fallback.steps;
        System.out.println("PASS AllStarLink alternate and recovered routes use fresh port and IP before login");
    }
    static void activeAlternate()throws Exception{
        class Routes extends AslResolverTest {
            InetSocketAddress hint;
            int requests;
            boolean cancel,failed;
            InetSocketAddress cached;
            int reads;
            public InetSocketAddress cachedEndpoint(String node){reads++;return cached;}
            Routes()throws Exception{}
            public InetSocketAddress activeEndpoint(String node,BooleanSupplier running)throws IOException{
                assert node.equals("12345")&&running.getAsBoolean();
                requests++;
                if(cancel)active=false;
                if(failed)throw new IOException();
                return hint;
            }
        }
        for(String test:List.of("active","samePort","failed","old","private","retired","port","demoted","missing","cancel","one")){
            Routes t=new Routes();
            InetAddress second=InetAddress.getByName("192.0.2.5"),last=InetAddress.getByName("192.0.2.7");
            t.pool=List.of(t.good,second,InetAddress.getByName("192.0.2.6"),last,InetAddress.getLoopbackAddress());
            byte[] dns=AslRouteTest.response(4569,22),other=AslRouteTest.response(4570,22);
            int n=dns.length;
            t.override=Arrays.copyOf(dns,n+20);
            t.override[7]=2;
            System.arraycopy(other,n-20,t.override,n,20);
            if(test.equals("demoted"))t.override[n+13]=40;
            t.cached=new InetSocketAddress(InetAddress.getByAddress(last.getAddress()),4570);
            AslRoute.History initial=new AslRoute.History();
            InetSocketAddress warm=AslResolver.resolve("12345",()->true,t,initial);
            boolean lower=test.equals("demoted");
            assert warm.getAddress()==(lower?t.good:last)&&warm.getPort()==(lower?4569:4570);
            assert t.requests==0&&t.reads==1;
            initial.tried(warm);
            initial.answered();
            AslRoute.History moved=new AslRoute.History();
            moved.inherit(initial);
            t.cached=new InetSocketAddress(second,4569);
            assert AslResolver.resolve("12345",()->true,t,moved).equals(warm);
            assert t.requests==0&&t.reads==1;
            t.cached=new InetSocketAddress(last,4599);
            assert AslResolver.resolve("12345",()->true,t).getPort()==4569;
            t.cached=null;
            t.steps.clear();
            AslRoute.History start=new AslRoute.History();
            InetSocketAddress first=AslResolver.resolve("12345",()->t.active,t,start);
            assert t.requests==0&&first.getAddress().equals(t.good)&&first.getPort()==4569;
            start.tried(first);
            t.hint=new InetSocketAddress(InetAddress.getByAddress(last.getAddress()),4570);
            switch(test){
                case "samePort":t.hint=new InetSocketAddress(last,4569);break;
                case "failed":t.failed=true;break;
                case "old":t.hint=first;break;
                case "private":t.hint=new InetSocketAddress(InetAddress.getLoopbackAddress(),4570);break;
                case "retired":t.pool=List.of(t.good,second);break;
                case "port":t.hint=new InetSocketAddress(last,4599);break;
                case "missing":t.hint=null;break;
                case "cancel":t.cancel=true;break;
                case "one":t.pool=List.of(t.good);break;
            }
            AslRoute.History retry=new AslRoute.History();
            retry.inherit(start);retry.requireNew();
            InetSocketAddress next;
            try{next=AslResolver.resolve("12345",()->t.active,t,retry);}
            catch(IOException e){assert test.equals("cancel")&&!t.active;continue;}
            assert !test.equals("cancel");
            assert next.getAddress()==(test.equals("active")||test.equals("samePort")?last:test.equals("demoted")?second:t.good):test+" "+next;
            assert next.getPort()==(test.equals("demoted")||test.equals("samePort")?4569:4570);
            assert t.requests==(test.equals("one")?0:1);
            retry.tried(next);
            if(test.equals("one")){assert !retry.hasAlternative();continue;}
            assert retry.hasAlternative();
            AslRoute.History end=new AslRoute.History();
            end.inherit(retry);end.requireNew();
            InetSocketAddress third=AslResolver.resolve("12345",()->true,t,end);
            assert !third.equals(first)&&!third.equals(next)&&t.requests==1;
            end.tried(third);
            assert !end.hasAlternative();
        }
        System.out.println("PASS AllStarLink active alternate, priority, DNS changes, cancellation and bounded lookup");
    }
    static void freshNegative()throws Exception{
        byte[] empty=AslRoute.request("12345");empty[2]=(byte)129;empty[3]=(byte)128;
        for(boolean alternate:new boolean[]{false,true}){
            AslRoute.History first=new AslRoute.History();
            AslResolverTest t=new AslResolverTest();
            first.tried(new InetSocketAddress(t.good,4568));
            if(!alternate)first.answered();
            for(int cancel=0;cancel<=3;cancel++){
                AslRoute.History next=new AslRoute.History();
                next.inherit(first);
                if(alternate)next.requireNew();
                t.steps.clear();t.active=true;t.override=empty;t.cancelAfter=cancel;
                try{
                    InetSocketAddress result=AslResolver.resolve("12345",()->t.active,t,next);
                    assert cancel==0&&result.equals(new InetSocketAddress(t.good,4578));
                }catch(IOException e){assert cancel!=0&&e.getMessage().equals("AllStarLink cancelled"):e;}
                assert t.steps.equals(List.of("SRV2","A2","stats2").subList(0,cancel==0?3:cancel)):t.steps;
            }
        }
        System.out.println("PASS fresh empty SRV goes straight to verified directory on alternate and reconnect, cancellation at every step");
    }
    static void serviceAppears()throws Exception{
        byte[] empty=AslRoute.request("12345");empty[2]=(byte)129;empty[3]=(byte)128;
        for(boolean recovery:new boolean[]{false,true})for(boolean timeout:new boolean[]{false,true})
        for(String result:List.of("published","invalid","cancelled","absent")){
            AslResolverTest t=new AslResolverTest(){
                int lookups;
                public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
                    step(fresh?"SRV2":"SRV");
                    if(lookups<2)return timeout?null:empty;
                    assert fresh;
                    if(result.equals("cancelled"))active=false;
                    if(result.equals("invalid"))return new byte[]{0};
                    if(result.equals("absent"))return empty;
                    return AslRouteTest.response(4588,22);
                }
                public List<InetAddress> addresses(String name,boolean fresh,BooleanSupplier running){
                    step(fresh?"A2":"A");
                    return ++lookups==1?List.of():List.of(good);
                }
            };
            AslRoute.History history=new AslRoute.History();
            if(recovery)history.inherit(new AslRoute.History());
            try{
                InetSocketAddress route=AslResolver.resolve("12345",()->t.active,t,history);
                assert result.equals("published")||result.equals("absent");
                assert route.equals(new InetSocketAddress(t.good,result.equals("published")?4588:4578)):route+" "+t.steps;
            }catch(IOException e){
                assert result.equals("invalid")&&e.getMessage().equals("Invalid AllStarLink DNS response")||
                    result.equals("cancelled")&&e.getMessage().equals("AllStarLink cancelled"):e;
            }
            String initial=recovery?(timeout?"SRV2 SRV2 A2":"SRV2 A2"):"SRV SRV2 A";
            assert String.join(" ",t.steps).equals(initial+" A2 SRV2"+(result.equals("absent")?" stats2":"")):t.steps;
        }
        System.out.println("PASS 16 AllStarLink service changes after empty address lookup on initial connection and recovery");
    }
    static void movedDuringFreshLookup()throws Exception{
        for(boolean recovery:new boolean[]{false,true})for(boolean timeout:new boolean[]{false,true})
        for(String outcome:List.of("moved","withdrawn","invalid","cancelled","stable")){
            AslResolverTest t=new AslResolverTest(){
                int queries;
                public byte[] service(String node,boolean fresh,BooleanSupplier running)throws IOException{
                    step(fresh?"SRV2":"SRV");
                    if(!fresh)return null;
                    if(++queries==1)return AslRouteTest.response(4569,22);
                    if(outcome.equals("cancelled"))active=false;
                    if(outcome.equals("invalid"))return new byte[]{0};
                    if(outcome.equals("withdrawn"))return null;
                    return AslRouteTest.response(outcome.equals("stable")?4569:4589,22);
                }
                boolean first=true;
                public List<InetAddress> addresses(String host,boolean fresh,BooleanSupplier running){
                    assert fresh;
                    step("A2");
                    if(first){first=false;return timeout?null:List.of();}
                    return List.of(good);
                }
            };
            AslRoute.History history=new AslRoute.History();
            if(recovery)history.inherit(new AslRoute.History());
            try{
                InetSocketAddress result=AslResolver.resolve("12345",()->t.active,t,history);
                assert !outcome.equals("invalid")&&!outcome.equals("cancelled");
                int port=outcome.equals("withdrawn")?4578:outcome.equals("stable")?4569:4589;
                assert result.equals(new InetSocketAddress(t.good,port)):outcome+" "+result+" "+t.steps;
            }catch(IOException error){
                String message=outcome.equals("cancelled")?"AllStarLink cancelled":"Invalid AllStarLink DNS response";
                assert (outcome.equals("invalid")||outcome.equals("cancelled"))&&message.equals(error.getMessage()):error;
            }
            String expected=(recovery?"":"SRV ")+"SRV2 A2 A2 SRV2"+(outcome.equals("withdrawn")?" stats2":"");
            assert String.join(" ",t.steps).equals(expected):t.steps;
        }
        System.out.println("PASS 20 AllStarLink port rechecks after missing fresh addresses, cancellation and withdrawal");
    }
    public static void main(String[] args)throws Exception{
        serviceAppears();
        movedDuringFreshLookup();
        activeAlternate();
        freshNegative();
        recoveryOrder();mismatches();
        partialMovement();silentSingle();movement();
        alternatives();
        addressBudget();
        new AslResolverTest().run(4575,"SRV A");
        AslResolverTest t=new AslResolverTest();t.retry=true;t.run(4575,"SRV SRV2 A2");
        t=new AslResolverTest();t.offline=true;t.run(4568,"SRV SRV2 A stats");
        t=new AslResolverTest();t.offline=t.noMatch=true;t.run(0,"SRV SRV2 A stats");
        t=new AslResolverTest();t.noIP=true;t.run(0,"SRV A A2");
        t=new AslResolverTest();t.offline=t.privateOnly=true;t.run(0,"SRV SRV2 A");
        t=new AslResolverTest();t.active=false;t.run(0,"");
        for(int i=1;i<=4;i++){
            t=new AslResolverTest();t.offline=true;t.cancelAfter=i;
            t.run(0,String.join(" ",Arrays.copyOf(new String[]{"SRV","SRV2","A","stats"},i)));
        }
        t=new AslResolverTest();t.override=new byte[]{0};t.run(0,"SRV");
        t=new AslResolverTest();t.override=remote();t.run(0,"SRV");
        try{AslRoute.service("12345",remote());throw new AssertionError();}
        catch(IOException expected){assert expected.getMessage().equals("Remote base not supported");}
        byte[] empty=AslRoute.request("12345");empty[2]=(byte)129;empty[3]=(byte)128;
        t=new AslResolverTest();t.override=empty;t.run(4568,"SRV SRV2 A stats");
        // Do not treat truncated authority and additional sections as a missing service.
        empty[9]=1;t=new AslResolverTest();t.override=empty;t.run(0,"SRV");
        empty[9]=0;empty[11]=1;
        byte[] opt=Arrays.copyOf(empty,empty.length+11);opt[empty.length+2]=41;
        t=new AslResolverTest();t.override=opt;t.run(4568,"SRV SRV2 A stats");
        t=new AslResolverTest();t.override=Arrays.copyOf(opt,opt.length-1);t.run(0,"SRV");
        CompletableFuture<Integer> future=new CompletableFuture<>();
        assert AslResolver.await(future,()->true,5)==null;
        int[] polls={0};
        try{AslResolver.await(future,()->++polls[0]<2,3000);throw new AssertionError();}
        catch(IOException cancelled){assert polls[0]==2;}
        future.complete(3);
        assert AslResolver.await(future,()->true,100)==3;
        Thread.currentThread().interrupt();
        try{AslResolver.await(future,()->true,100);throw new AssertionError();}
        catch(IOException stopped){assert Thread.interrupted();}
        System.out.println("PASS ASL retry, validated fallback, remote-base refusal, cancellation at each stage, timeout and interrupt");
    }
}
