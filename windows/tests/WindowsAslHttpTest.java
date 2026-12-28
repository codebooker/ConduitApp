package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;

/** No network. Retire the request inside the last read or during cleanup. */
final class WindowsAslHttpTest {
    static class Reply extends HttpsURLConnection {
        final byte[] bytes;
        final String framing,step,change;
        volatile long now;
        volatile boolean active=true;
        boolean closed,disconnected,eof,moved;
        Reply(String text,String framing,String step,String change)throws Exception{
            super(URI.create("https://example.invalid").toURL());
            bytes=text.getBytes(StandardCharsets.UTF_8);
            this.framing=framing;this.step=step;this.change=change;
        }
        void retire(String at){
            if(!step.equals(at))return;
            switch(change){
                case "timeout"->now=7000;
                case "cancel"->active=false;
                case "interrupt"->Thread.currentThread().interrupt();
                case "route"->moved=true;
            }
        }
        public void connect(){throw new AssertionError();}
        public void disconnect(){
            disconnected=true;retire("disconnect");
            if(change.equals("failure")&&step.equals("disconnect"))throw new IllegalStateException();
        }
        public boolean usingProxy(){return false;}
        public String getCipherSuite(){return null;}
        public java.security.cert.Certificate[] getLocalCertificates(){return null;}
        public java.security.cert.Certificate[] getServerCertificates(){return null;}
        public OutputStream getOutputStream(){return OutputStream.nullOutputStream();}
        public int getResponseCode(){return 200;}
        public String getContentEncoding(){return framing.equals("encoded")?"gzip":null;}
        public String getHeaderField(String name){
            return framing.equals("chunked")&&"Transfer-Encoding".equalsIgnoreCase(name)?"chunked":null;
        }
        public long getContentLengthLong(){
            return switch(framing){
                case "exact"->bytes.length;
                case "short","chunked","encoded"->bytes.length+1;
                case "over"->bytes.length-1;
                default->-1;
            };
        }
        public InputStream getInputStream(){
            return new ByteArrayInputStream(bytes){
                public int read(byte[] out,int off,int len){
                    int n=super.read(out,off,framing.equals("over")?len:Math.min(3,len));
                    if(n<0){eof=true;retire("eof");}
                    else if(available()==0)retire("last");
                    return n;
                }
                public void close()throws IOException{
                    closed=true;retire("close");
                    if(change.equals("failure")&&step.equals("close"))throw new IOException();
                }
            };
        }
    }
    static void servicePauses()throws Exception{
        var gate=new AslBackoff("test");
        try{gate.response(503,"37",100,0);throw new AssertionError();}catch(IOException expected){}
        assert gate.remainingSeconds(100)==37&&gate.remainingSeconds(1100)==36;
        assert gate.remainingSeconds(37099)==1&&gate.remainingSeconds(37100)==0;
        for(boolean node:new boolean[]{true,false}){
            for(int code:new int[]{503,429})for(String wait:new String[]{null,"37"}){
                var http=new Reply("ignored","exact","",""){
                    public int getResponseCode(){return code;}
                    public String getHeaderField(String name){return "Retry-After".equalsIgnoreCase(name)?wait:null;}
                    public InputStream getInputStream(){throw new AssertionError("read refusal body");}
                };
                var body=new byte[]{1,2,3};
                try{
                    if(node)NodeRegistry.exchange(http,body,"54321",()->true,()->0,null);
                    else AslPortal.exchange(http,body,()->true,()->0);
                    throw new AssertionError("accepted "+code);
                }catch(IOException e){
                    String reason=node?NodeLease.failureReason(e):e.getMessage();
                    boolean retry=node&&code==503&&wait==null;
                    assert RouteChange.retryable(reason)==retry:reason+" "+code+" "+wait;
                    if(code==429||wait!=null){
                        assert reason.contains("rate limit"):reason;
                        String notice=AslPortal.waitNotice(reason,Master.now());
                        assert notice.startsWith(node?"Node registration":"WT portal"):notice;
                        assert notice.contains("Retry in ")&&!RouteChange.retryable(notice):notice;
                    }
                    assert http.disconnected&&Arrays.equals(body,new byte[3]);
                }
            }
        }
        System.out.println("PASS Node and WT 503 and 429 with and without Retry-After, no portal credential retry");
    }
    static void exercise(boolean node,boolean denied,String frame,String step,String change)throws Exception{
        String text=node?"{\"data\":{\"54321\":\""+(denied?"denied":"successfully registered")+"\"},\"ipaddr\":\"8.8.8.8\",\"refresh\":45}":
            "{\"status\":"+!denied+",\"auth-token\":\""+"a".repeat(64)+"\"}";
        String refusal=node?"AllStarLink registration declined • check node password":"AllStarLink declined login • check account";
        var http=new Reply(text,frame,step,change);
        var body=new byte[]{1,2,3};
        boolean incomplete=frame.equals("short")||frame.equals("over");
        String label=node+" "+denied+" "+frame+" "+step+" "+change;
        try{
            var path=new AslPath(address->new long[]{http.moved?2:1});
            if(node){
                int delay=NodeRegistry.exchange(http,body,"54321",()->http.active,()->http.now,path);
                assert delay==45;
            }else{
                byte[] token=AslPortal.exchange(http,body,()->http.active,()->http.now,path);
                assert token.length==64;
            }
            assert !incomplete&&!denied&&step.isEmpty():label;
        }catch(IOException e){
            if(incomplete)assert e instanceof EOFException:label+" "+e;
            else if(denied)assert refusal.equals(e.getMessage()):label+" "+e;
            else assert switch(change){
                case "timeout"->e instanceof SocketTimeoutException;
                case "route"->"AllStarLink network unavailable".equals(e.getMessage());
                case "failure"->e instanceof EOFException;
                case "interrupt","cancel"->"AllStarLink cancelled".equals(e.getMessage());
                default->false;
            }:label+" "+e;
        }finally{
            boolean interrupted=Thread.interrupted();
            assert interrupted==change.equals("interrupt"):label;
            assert http.closed&&http.disconnected&&Arrays.equals(body,new byte[3]):label;
        }
        if(!incomplete)assert http.eof!=frame.equals("exact"):label;
    }
    static void adapterChanges()throws Exception{
        var target=new InetSocketAddress("127.0.0.1",4569);
        int count=0;
        for(boolean node:new boolean[]{true,false})for(int route=0;route<5;route++)
        for(String step:new String[]{"stream","last","disconnect"}){
            // Move one interface with unchanged gateways and source, or
            // replace either half of the IPv6 router on the same interface.
            long[][] routes={{1,2,0},{3,4,5},{6,7,8}};
            var changed=routes[route<3?route:1];
            int field=route<3?0:route-2;
            var path=new AslPath(a->routes[a==null?0:2].clone(),()->routes[1].clone());
            path.select(target,new AslRoute.History());
            String text=node?"{\"data\":{\"54321\":\"successfully registered\"},\"ipaddr\":\"8.8.8.8\",\"refresh\":45}":
                "{\"status\":true,\"auth-token\":\""+"a".repeat(64)+"\"}";
            if(node){
                // Reuse the established route on the second registration.
                var first=new Reply(text,"exact","","");
                assert NodeRegistry.exchange(first,new byte[]{1},"54321",()->true,()->0,path)==45;
            }
            var sent=new ByteArrayOutputStream();
            var http=new Reply(text,"exact",step,""){
                void retire(String at){if(step.equals(at))changed[field]++;}
                public OutputStream getOutputStream(){retire("stream");return sent;}
            };
            var body=new byte[]{1,2,3};
            try{
                if(node)NodeRegistry.exchange(http,body,"54321",()->true,()->0,path);
                else AslPortal.exchange(http,body,()->true,()->0,path);
                throw new AssertionError("Accepted changed interface "+route+" at "+step);
            }catch(IOException e){
                assert "AllStarLink network unavailable".equals(e.getMessage()):e;
            }
            assert sent.size()==(step.equals("stream")?0:3);
            assert http.disconnected&&Arrays.equals(body,new byte[3]);
            changed[field]--;
            assert path.get()==null;
            new AslPath(a->routes[a==null?0:2].clone(),()->routes[1].clone()).select(target,new AslRoute.History());
            count++;
        }
        assert new AslPath(a->new long[0],()->null).get()==null;
        assert new AslPath(a->new long[0],()->new long[0]).get()!=null;
        System.out.println("PASS "+count+" interface and IPv6 router changes during WT login and Node refresh");
    }
    static void stalled(boolean node,String stage,boolean timeout)throws Exception{
        var blocked=new CountDownLatch(1);
        var released=new CountDownLatch(1);
        var sent=new ByteArrayOutputStream();
        var http=new Reply("","exact","",""){
            void stall(){
                blocked.countDown();
                try{if(!released.await(3,TimeUnit.SECONDS))throw new AssertionError("stalled "+stage);}
                catch(InterruptedException e){throw new AssertionError(e);}
            }
            @Override public OutputStream getOutputStream(){
                if(stage.equals("setup"))stall();
                return new FilterOutputStream(sent){
                    @Override public void write(byte[] data,int off,int count)throws IOException{
                        if(stage.equals("write"))stall();
                        out.write(data,off,count);
                    }
                };
            }
            @Override public int getResponseCode(){
                if(stage.equals("headers"))stall();
                return 200;
            }
            @Override public InputStream getInputStream(){
                return new ByteArrayInputStream(bytes){
                    @Override public int read(byte[] data,int off,int count){
                        stall();
                        return -1;
                    }
                };
            }
            @Override public void disconnect(){super.disconnect();released.countDown();}
        };
        var body=new byte[]{1,2,3};
        var worker=new FutureTask<Void>(()->{
            try{
                if(node)NodeRegistry.exchange(http,body,"54321",()->http.active,()->http.now,null);
                else AslPortal.exchange(http,body,()->http.active,()->http.now,null);
                throw new AssertionError("accepted retired "+stage);
            }catch(IOException expected){
                if(stage.equals("read"))assert expected instanceof EOFException:expected;
                else if(timeout)assert expected instanceof SocketTimeoutException:expected;
                else assert "AllStarLink cancelled".equals(expected.getMessage()):expected;
            }
            return null;
        });
        Thread.ofPlatform().daemon().start(worker);
        try{
            assert blocked.await(1,TimeUnit.SECONDS);
            if(timeout)http.now=7000;else http.active=false;
            worker.get(1500,TimeUnit.MILLISECONDS);
            assert http.disconnected&&Arrays.equals(body,new byte[3]);
            if(stage.equals("setup"))assert sent.size()==0;
        }finally{released.countDown();}
    }
    static void cancelledDuringSnapshot(boolean node,boolean interrupt)throws Exception{
        var http=new Reply("","fixed","",""){
            public OutputStream getOutputStream(){throw new AssertionError("Opened cancelled login");}
        };
        Thread owner=Thread.currentThread();
        var path=new AslPath(address->{
            if(interrupt)owner.interrupt();else http.active=false;
            return new long[]{1,2,3};
        });
        byte[] body={1,2,3};
        try{
            if(node)NodeRegistry.exchange(http,body,"54321",()->http.active,Master::now,path);
            else AslPortal.exchange(http,body,()->http.active,Master::now,path);
            throw new AssertionError("Accepted cancelled login");
        }catch(IOException cancelled){
            assert "AllStarLink cancelled".equals(cancelled.getMessage()):cancelled;
            assert http.disconnected&&Arrays.equals(body,new byte[3]);
        }finally{assert Thread.interrupted()==interrupt;}
    }
    static void blockedRoute(boolean node,boolean candidate)throws Exception{
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var returned=new CountDownLatch(1);
        var writes=new ByteArrayOutputStream();
        var http=new Reply("","fixed","",""){
            public OutputStream getOutputStream(){return writes;}
        };
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        var path=new AslPath(address->{
            if(candidate?address!=null:calls.incrementAndGet()==2){
                entered.countDown();
                try{release.await(2,TimeUnit.SECONDS);}
                catch(InterruptedException e){throw new AssertionError(e);}
                finally{returned.countDown();}
            }
            return new long[]{1,2,3};
        });
        byte[] body={1,2,3};
        var history=new AslRoute.History();
        long started=Master.now();
        try{
            if(candidate)path.select(new InetSocketAddress("127.0.0.1",4569),history);
            else if(node)NodeRegistry.exchange(http,body,"54321",()->true,Master::now,path);
            else AslPortal.exchange(http,body,()->true,Master::now,path);
            throw new AssertionError("Accepted stalled route");
        }catch(IOException failure){
            assert Master.now()-started<900&&entered.getCount()==0&&returned.getCount()==1:"Windows route check stalled setup";
            assert "AllStarLink network unavailable".equals(failure.getMessage()):failure;
            assert writes.size()==0&&!history.freshLookup()&&!history.hasAlternative();
            if(!candidate)assert http.disconnected&&Arrays.equals(body,new byte[3]);
            assert new AslPath(address->new long[]{4,5,6}).get()!=null;
        }finally{release.countDown();}
        assert returned.await(1,TimeUnit.SECONDS)&&path.get()==null;
    }
    static void queuedRegistration()throws Exception{
        NodeRegistry.reserve(()->true);
        try{
            for(boolean interrupt:new boolean[]{true,false}){
                var entered=new CountDownLatch(1);
                var active=new java.util.concurrent.atomic.AtomicBoolean(true);
                var worker=new FutureTask<Void>(()->{
                    try{
                        NodeRegistry.reserve(()->{entered.countDown();return active.get();});
                        NodeRegistry.release();throw new AssertionError("overlapping registration");
                    }catch(IOException stop){
                        assert stop.getMessage().equals("AllStarLink cancelled");
                        assert Thread.currentThread().isInterrupted()==interrupt;
                    }
                    return null;
                });
                var thread=Thread.ofPlatform().daemon().start(worker);
                assert entered.await(1,TimeUnit.SECONDS);
                if(interrupt)thread.interrupt();else active.set(false);
                worker.get(1,TimeUnit.SECONDS);
            }
        }finally{NodeRegistry.release();}
    }
    public static void main(String[] args)throws Exception{
        if(!WindowsAslHttpTest.class.desiredAssertionStatus())throw new AssertionError();
        adapterChanges();
        queuedRegistration();
        for(boolean node:new boolean[]{true,false})for(boolean interrupt:new boolean[]{true,false})
            cancelledDuringSnapshot(node,interrupt);
        System.out.println("PASS cancelled and interrupted Node and WT route checks never open the HTTP stream");
        blockedRoute(true,true);
        blockedRoute(true,false);
        blockedRoute(false,false);
        System.out.println("PASS stalled AllStarLink candidate, Node and WT route checks, no body written or late login");
        for(boolean node:new boolean[]{false,true})for(boolean timeout:new boolean[]{false,true})
            for(String stage:new String[]{"setup","write","headers","read"})stalled(node,stage,timeout);
        System.out.println("PASS queued registration cancellation and 16 stalled Node and WT exchanges");
        int cases=0;
        for(boolean node:new boolean[]{true,false})for(boolean denied:new boolean[]{true,false}){
            for(String frame:new String[]{"unknown","exact","short","over","encoded","chunked"}){
                exercise(node,denied,frame,"","");cases++;
            }
            for(String step:new String[]{"last","eof","close","disconnect"})
                for(String change:new String[]{"timeout","interrupt","cancel","route","failure"}){
                    if(change.equals("failure")&&!step.equals("close")&&!step.equals("disconnect"))continue;
                    exercise(node,denied,step.equals("last")?"exact":"unknown",step,change);cases++;
                }
        }
        servicePauses();
        System.out.println("PASS "+cases+" Node and WT HTTP framing, complete refusals and retired success replies");
    }
}
