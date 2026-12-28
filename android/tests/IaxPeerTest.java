package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static local.relay.voice.IaxFrame.*;

final class IaxPeerTest implements IaxPeer.Listener {
    java.util.function.BooleanSupplier guard;
    public java.util.function.BooleanSupplier radioPlaybackGuard(){return guard;}
    long now;
    boolean running=true,online,offline,busy;
    int packets,ends,heartbeats;
    final boolean locked;
    final IaxPeer peer;
    IaxPeerTest(boolean locked){
        this.locked=locked;
        peer=new IaxPeer(99,"N0ABC","fixture","12345","iaxrpt",new byte[]{1},locked,this,()->now);
    }
    public boolean running(){return running;}
    public void online(IaxCodec codec){assert !online&&codec==IaxCodec.ULAW;online=true;}
    public void heartbeat(){heartbeats++;}
    public void busy(boolean active){busy=active;}
    public void audio(short[] pcm){
        if(pcm==null){ends++;return;}
        assert busy&&pcm.length==160&&pcm[0]==32124;packets++;
    }
    public void offline(){offline=true;}
    final class Wire extends DatagramSocket {
        final List<IaxFrame> sent=new ArrayList<>();
        int step,timeout;boolean stalled;
        Wire()throws SocketException{super((SocketAddress)null);}
        public boolean isConnected(){return true;}
        public void setSoTimeout(int n){timeout=n;}
        public void send(DatagramPacket p){
            assert !isBound()&&p.getAddress()==null;
            sent.add(IaxFrame.parse(p.getData(),p.getLength()));
        }
        public void receive(DatagramPacket p)throws IOException{
            byte[] b;
            assert !isBound()&&p.getLength()==MAX+1;
            now+=20;
            switch(step++){
            case 0:
                assert sent.size()==1&&sent.get(0).command(NEW)&&timeout==500;
                b=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
            case 1:
                assert !online&&!peer.ready();
                b=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);break;
            case 2:
                assert online&&timeout==10000&&peer.ready()!=locked;
                b=stalled?full(47,99,40,2,1,CONTROL,KEY,EMPTY):full(47,99,40,2,1,VOICE,4,positive());break;
            case 3:
                if(stalled){
                    assert busy&&!peer.ready();now+=10100;throw new SocketTimeoutException();
                }
                assert busy&&!peer.ready()&&timeout==400;
                b=mini(47,60,positive());break;
            case 4:
                if(stalled){
                    assert busy&&!peer.ready()&&sent.get(sent.size()-1).command(PING);
                    b=full(47,99,now,3,2,IAX,ACK,EMPTY);break;
                }
                assert packets==2;
                now+=420;throw new SocketTimeoutException();
            case 5:
                assert !busy&&ends==1;
                if(locked)IaxCallTest.denied(()->peer.write(new short[160]));
                else{
                    peer.write(new short[160]);now+=20;peer.write(new short[160]);peer.release();
                }
                now=11000;throw new SocketTimeoutException();
            case 6:
                assert sent.get(sent.size()-1).command(PING);
                running=false;return;
            default:throw new AssertionError();
            }
            System.arraycopy(b,0,p.getData(),0,b.length);p.setLength(b.length);
        }
        byte[] positive(){byte[] b=new byte[160];Arrays.fill(b,(byte)128);return b;}
    }
    void exercise()throws Exception{
        try(Wire wire=new Wire()){
            peer.run(new TestPeer(wire));
            assert heartbeats==1&&offline&&!peer.ready()&&!wire.isBound();
            assert wire.sent.get(wire.sent.size()-1).command(HANGUP);
            assert wire.sent.stream().filter(f->f.type==VOICE&&!f.retry).count()==(locked?0:2);
            assert wire.sent.stream().filter(f->f.type==CONTROL&&!f.retry).count()==(locked?0:2);
        }
    }
    void stalled()throws Exception{
        try(Wire wire=new Wire()){
            wire.stalled=true;
            try{peer.run(new TestPeer(wire));throw new AssertionError();}
            catch(IOException e){assert e.getMessage().equals("IAX carrier stalled");}
            assert offline&&!busy&&!peer.ready()&&wire.sent.stream().noneMatch(f->f.type==CONTROL||f.type==VOICE);
        }
    }
    void carrierLoss(boolean speech,boolean reply,boolean unkey)throws Exception{
        List<Long> probes=new ArrayList<>();
        ReflectorPeer clocked=new ReflectorPeer(){
            int step;
            boolean replied;
            public void send(byte[] data){
                IaxFrame f=parse(data,data.length);
                assert f.type==IAX;
                if(f.command(PING))probes.add(now);
            }
            public int readFor(byte[] buffer,long wait){
                assert wait>0;
                byte[] packet;
                switch(step++){
                case 0:packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());break;
                case 1:packet=full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);break;
                case 2:packet=full(47,99,40,2,1,CONTROL,KEY,EMPTY);break;
                default:
                    if(unkey&&replied&&!busy){
                        assert peer.ready()!=locked;
                        running=false;return 0;
                    }
                    assert !peer.ready()&&busy;
                    if(speech&&step==4){
                        byte[] pcm=new byte[160];Arrays.fill(pcm,(byte)128);
                        packet=full(47,99,60,3,1,VOICE,4,pcm);
                    }else if(reply&&!replied&&!probes.isEmpty()){
                        replied=true;
                        packet=full(47,99,80,speech?4:3,2,IAX,PONG,EMPTY);
                    }else if(unkey&&replied){
                        packet=full(47,99,100,speech?5:4,2,CONTROL,UNKEY,EMPTY);
                    }else{now+=wait;return 0;}
                }
                now+=20;
                System.arraycopy(packet,0,buffer,0,packet.length);return packet.length;
            }
        };
        try{peer.run(clocked);assert unkey;}
        catch(IOException e){
            assert !unkey&&now==(speech?10080:10060):now;
            assert e.getMessage().equals(reply?"IAX carrier stalled":"IAX connection timed out"):e;
            assert RouteChange.retryable(e.getMessage())!=reply;
        }
        assert offline&&!busy&&!peer.ready()&&ends==(speech?1:0);
        assert probes.size()==(reply?1:5)&&probes.get(0)==(speech?1580:1560):probes;
    }
    void silent(boolean alternate,boolean reply)throws Exception{
        List<Long> sends=new ArrayList<>();
        ReflectorPeer clocked=new ReflectorPeer(){
            boolean sent;
            public void send(byte[] data){
                assert parse(data,data.length).command(NEW);
                sends.add(now);
            }
            public int readFor(byte[] buffer,long wait){
                assert wait>0;
                if(reply&&!sent&&now+wait>=4999){
                    sent=true;now=4999;
                    byte[] token=full(43,99,1,0,1,IAX,CALLTOKEN,new Elements().text(54,"fixture").bytes());
                    System.arraycopy(token,0,buffer,0,token.length);return token.length;
                }
                now+=wait;return 0;
            }
        };
        try{peer.run(clocked,alternate);throw new AssertionError();}
        catch(IOException e){
            assert now==(reply?16499:alternate?5000:11500):now;
            assert peer.responded()==reply&&!online&&offline;
            assert sends.subList(0,4).equals(List.of(0L,500L,1500L,3500L));
            assert sends.size()==(reply?9:alternate?4:5):sends;
        }
    }
    void unfinishedSetup(boolean challenge,boolean sleep,boolean failHangup)throws Exception{
        List<IaxFrame> sent=new ArrayList<>();
        ReflectorPeer wire=new ReflectorPeer(){
            public void send(byte[] data)throws IOException{
                IaxFrame frame=parse(data,data.length);
                sent.add(frame);
                if(failHangup&&frame.command(HANGUP))throw new SocketException("test cleanup failure");
            }
            public int readFor(byte[] buffer,long wait){
                assert wait>0;
                if(now!=0){now=sleep?30000:now+wait;return 0;}
                now=20;
                byte[] packet=challenge?
                    full(47,99,10,0,1,IAX,AUTHREQ,new Elements().number(14,2,2).text(15,"fixture").bytes()):
                    full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());
                System.arraycopy(packet,0,buffer,0,packet.length);
                return packet.length;
            }
        };
        try{peer.run(wire,true);throw new AssertionError("unfinished setup succeeded");}
        catch(IOException timeout){
            assert timeout.getMessage().equals(challenge&&!sleep?"IAX acknowledgment timed out":"IAX node did not answer"):timeout;
            assert timeout.getSuppressed().length==(failHangup?1:0);
        }
        assert peer.responded()&&!online&&offline&&!peer.ready()&&packets==0;
        assert now==(sleep?30000:challenge?11520:20000):now;
        assert sent.stream().filter(f->f.command(HANGUP)).count()==1:"missing or duplicate setup hangup";
        IaxFrame last=sent.get(sent.size()-1);
        assert last.command(HANGUP)&&last.destination==47&&last.source==99;
        assert last.in==1&&last.out==(challenge?2:1)&&last.number(42,1)==16;
    }
    void queuedDecline(int delay,int prefix,boolean challenge)throws Exception{
        List<Integer> sent=new ArrayList<>();
        ReflectorPeer wire=new ReflectorPeer(){
            int reads;
            public void send(byte[] data){
                sent.add(parse(data,data.length).code);
                now=delay;
            }
            public int readNow(byte[] buffer){
                assert reads<8;
                byte[] packet=reads++<prefix?full(43,99,1,0,1,IAX,ACK,EMPTY):
                    challenge?full(43,99,1,0,1,IAX,AUTHREQ,new Elements().number(14,2,2).text(15,"fixture").bytes()):
                    full(43,99,1,0,1,IAX,REJECT,EMPTY);
                System.arraycopy(packet,0,buffer,0,packet.length);
                return packet.length;
            }
            public int readFor(byte[] buffer,long wait){
                assert challenge&&sent.equals(List.of(NEW,ACK,AUTHREP)):sent;
                byte[] refusal=full(43,99,2,1,2,IAX,REJECT,EMPTY);
                System.arraycopy(refusal,0,buffer,0,refusal.length);
                return refusal.length;
            }
        };
        try{peer.run(wire,true);throw new AssertionError();}
        catch(IOException e){assert e.getMessage().equals("IAX node declined the call"):e;}
        assert sent.equals(challenge?List.of(NEW,ACK,AUTHREP,ACK):List.of(NEW,ACK)):sent;
        assert peer.responded()&&offline&&!online;
    }
    void keyedWindow(){
        assert peer.keyedRemaining()==0;
        peer.carrier(true);
        assert peer.keyedRemaining()==1500;
        now+=1200;
        peer.carrier(true);
        assert peer.keyedRemaining()==300;
        peer.receive(new short[160]);
        assert peer.keyedRemaining()==1500;
        now+=1499;
        peer.conceal(new short[160]);
        assert peer.keyedRemaining()==1;
        now++;
        assert peer.keyedRemaining()==0;
        peer.receive(new short[160]);assert peer.keyedRemaining()==1500;
        peer.carrier(false);assert peer.keyedRemaining()==0;
        peer.receive(new short[160]);assert peer.keyedRemaining()==0;
        peer.close();
    }
    void queuedSpeech(boolean keyed,int noise)throws Exception{
        byte[] pcm=new byte[160];Arrays.fill(pcm,(byte)128);
        peer.run(new ReflectorPeer(){
            int step,reads;
            boolean due,ending;
            public void send(byte[] data){
                IaxFrame f=parse(data,data.length);
                assert f.type==IAX;
                if(noise<8)assert !f.command(PING):"unnecessary carrier probe";
            }
            private int copy(byte[] b,byte[] p){
                System.arraycopy(p,0,b,0,p.length);return p.length;
            }
            public int readNow(byte[] b){
                if(ending)return -1;
                assert due&&reads<8;
                if(reads++<noise)return 0;
                if(reads==noise+1)return copy(b,mini(47,80,pcm));
                return -1;
            }
            public int readFor(byte[] b,long wait){
                if(step++==0)return copy(b,full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                if(step==2)return copy(b,full(47,99,20,1,1,CONTROL,ANSWER,EMPTY));
                if(step==3&&keyed)return copy(b,full(47,99,40,2,1,CONTROL,KEY,EMPTY));
                if(step==(keyed?4:3))return copy(b,full(47,99,60,keyed?3:2,1,VOICE,4,pcm));
                if(!due){
                    assert busy&&packets==1&&wait==(keyed?1500:400);
                    now+=wait;due=true;return 0;
                }
                if(noise<8&&!ending){
                    assert packets==2&&ends==0&&busy&&!peer.ready():"split speech at idle timer";
                    assert wait==(keyed?1500:400);
                    ending=true;
                    if(keyed)return copy(b,full(47,99,100,4,1,CONTROL,UNKEY,EMPTY));
                    now+=wait;return 0;
                }else if(noise==8)assert reads==8&&packets==1&&ends==1;
                else assert ends==1&&!busy&&peer.ready()!=locked;
                running=false;return 0;
            }
        });
        assert ends==1&&offline&&!busy;
    }
    void expiredDeparture(boolean wokeWithPacket,int prefix,boolean text)throws Exception{
        List<Integer> sent=new ArrayList<>();
        ReflectorPeer wire=new ReflectorPeer(){
            int step,reads;
            public void send(byte[] data){sent.add(parse(data,data.length).code);}
            private int copy(byte[] b,byte[] p){
                System.arraycopy(p,0,b,0,p.length);return p.length;
            }
            public int readFor(byte[] b,long wait){
                if(step++==0)return copy(b,full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()));
                if(step==2)return copy(b,full(47,99,20,1,1,CONTROL,ANSWER,EMPTY));
                assert step==3&&online;
                now=30000;
                return wokeWithPacket?copy(b,full(47,99,30,2,1,IAX,ACK,EMPTY)):0;
            }
            public int readNow(byte[] b){
                assert reads<8&&now==30000;
                if(reads++<prefix){
                    switch(reads%4){
                        case 1:return copy(b,full(47,99,30,2,1,IAX,ACK,EMPTY));
                        case 2:return copy(b,full(48,99,30,2,1,IAX,HANGUP,EMPTY));
                        case 3:return copy(b,full(47,99,30,3,1,IAX,HANGUP,EMPTY));
                        default:return copy(b,mini(47,30,new byte[160]));
                    }
                }
                return copy(b,text?full(47,99,31,2,1,TEXT,0,"!!DISCONNECT!!".getBytes(java.nio.charset.StandardCharsets.US_ASCII)):
                    full(47,99,31,2,1,IAX,HANGUP,EMPTY));
            }
        };
        try{peer.run(wire);throw new AssertionError();}
        catch(IOException failure){
            String expected=prefix==8?"IAX connection timed out":text?"IAX node disconnected":"IAX call ended";
            assert expected.equals(failure.getMessage()):failure;
        }
        assert sent.equals(List.of(NEW,ACK,ACK,prefix==8?HANGUP:ACK)):sent;
        assert offline&&packets==0&&!peer.ready();
    }
    // Disconnect while a received packet is waiting on the same monitor
    // used by PTT. The socket read itself completed before cancellation.
    void cancelDuringDispatch(boolean challenge,boolean interrupt)throws Exception{
        List<Integer> sent=new ArrayList<>();
        CountDownLatch reading=new CountDownLatch(1),release=new CountDownLatch(1);
        ReflectorPeer wire=new ReflectorPeer(){
            int reads;
            public void send(byte[] data){sent.add(parse(data,data.length).code);}
            public int readFor(byte[] b,long wait){
                if(Thread.currentThread().isInterrupted())throw new AssertionError("read after interruption, sent "+sent);
                byte[] packet;
                if(!challenge&&reads++==0){
                    packet=full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes());
                }else{
                    packet=challenge?full(47,99,10,0,1,IAX,AUTHREQ,new Elements().number(14,2,2).text(15,"fixture").bytes()):
                        full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);
                    reading.countDown();
                    try{if(!release.await(3,TimeUnit.SECONDS))throw new AssertionError("reader not released");}
                    catch(InterruptedException e){throw new AssertionError(e);}
                }
                System.arraycopy(packet,0,b,0,packet.length);return packet.length;
            }
        };
        FutureTask<Void> task=new FutureTask<>(()->{
            try{peer.run(wire);assert !interrupt;}
            catch(IaxPeer.SetupFailure stopped){
                assert interrupt&&Thread.currentThread().isInterrupted();
                assert !stopped.alternate&&!stopped.inspectQueue;
            }
            return null;
        });
        Thread reader=new Thread(task);reader.setDaemon(true);reader.start();
        try{
            if(!reading.await(2,TimeUnit.SECONDS))throw new AssertionError("reader never started");
            synchronized(this){
                release.countDown();
                long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
                while(reader.getState()!=Thread.State.BLOCKED&&System.nanoTime()<until)Thread.sleep(1);
                assert reader.getState()==Thread.State.BLOCKED;
                if(interrupt)reader.interrupt();else running=false;
            }
            task.get(2,TimeUnit.SECONDS);
            assert sent.equals(challenge?List.of(NEW):List.of(NEW,ACK,HANGUP)):sent;
            assert offline&&!online&&!busy&&heartbeats==0&&!peer.ready();
        }finally{release.countDown();if(!task.isDone())task.cancel(true);}
    }
    void interruptQueued(boolean established)throws Exception{
        List<Integer> sent=new ArrayList<>();
        ReflectorPeer wire=new ReflectorPeer(){
            int reads;
            public void send(byte[] data){sent.add(parse(data,data.length).code);}
            public int readFor(byte[] bytes,long wait){
                if(established&&reads<2){
                    byte[] frame=reads++==0?
                        full(47,99,10,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()):
                        full(47,99,20,1,1,CONTROL,ANSWER,EMPTY);
                    System.arraycopy(frame,0,bytes,0,frame.length);
                    return frame.length;
                }
                now+=wait;
                return 0;
            }
            public int readNow(byte[] bytes){
                assert !Thread.currentThread().isInterrupted();
                byte[] frame=established?full(47,99,30,2,1,IAX,PING,EMPTY):
                    full(47,99,10,0,1,IAX,AUTHREQ,new Elements().number(14,2,2).text(15,"fixture").bytes());
                System.arraycopy(frame,0,bytes,0,frame.length);
                Thread.currentThread().interrupt();
                return frame.length;
            }
        };
        try{peer.run(wire);throw new AssertionError("ignored interruption");}
        catch(IaxPeer.SetupFailure stopped){assert !established&&!stopped.alternate&&!stopped.inspectQueue;}
        catch(IaxPeer.TransportFailure stopped){assert established;}
        finally{boolean interrupted=Thread.interrupted();assert interrupted;}
        assert online==established&&offline&&!peer.ready();
        assert sent.equals(established?List.of(NEW,ACK,ACK,HANGUP):List.of(NEW)):sent;
    }
    void setupEndRace(int first,int terminal,int delay,int mode)throws Exception{
        IaxPeer replacement=new IaxPeerTest(true).peer;
        replacement.inheritEnd(peer);
        boolean valid=mode<2&&(first!=CALLTOKEN||terminal!=INVAL);
        List<Integer> sent=new ArrayList<>();
        ReflectorPeer wire=new ReflectorPeer(){
            int reads,queued;
            public void send(byte[] data)throws IOException{
                IaxFrame f=parse(data,data.length);
                sent.add(f.code);
                if(mode==1&&reads>1&&f.command(ACK))throw new SocketException("final ACK failed");
            }
            public int readFor(byte[] bytes,long wait)throws IOException{
                if(reads++==0){
                    now=5;
                    byte[] data=first==ACCEPT?new Elements().number(9,4,4).bytes():
                        first==CALLTOKEN?new Elements().text(54,"token").bytes():
                        new Elements().number(14,2,2).text(15,"fixture").bytes();
                    byte[] packet=full(47,99,1,0,1,IAX,first,data);
                    System.arraycopy(packet,0,bytes,0,packet.length);return packet.length;
                }
                now=delay;
                if(mode==2)throw new InterruptedIOException();
                if(mode==3)throw new java.nio.channels.ClosedChannelException();
                throw new SocketException("route lost");
            }
            public int readNow(byte[] bytes){
                assert mode!=2&&mode!=3:"read after cancellation";
                if(++queued>2)return -1;
                // Ignore a late answer even when it precedes a real hangup.
                int seq=first==CALLTOKEN?0:1;
                byte[] packet=queued==1?full(47,99,2,seq,1,CONTROL,ANSWER,EMPTY):
                    full(47,mode==4?98:99,3,terminal==INVAL?77:seq,1,IAX,terminal,EMPTY);
                System.arraycopy(packet,0,bytes,0,packet.length);return packet.length;
            }
        };
        try{peer.run(wire,true);throw new AssertionError();}
        catch(IOException e){
            if(valid){
                String expected=terminal==REJECT?"IAX node declined the call":terminal==INVAL?
                    "IAX call no longer exists":"IAX call ended";
                assert expected.equals(e.getMessage())&&expected.equals(replacement.endReason()):
                    first+" / "+terminal+" / "+delay+" / "+mode+" "+e;
                assert !sent.contains(HANGUP):sent;
            }else assert e instanceof IaxPeer.SetupFailure&&replacement.endReason()==null:e;
        }
        assert peer.responded()&&offline&&!online&&packets==0&&!peer.ready();
        replacement.close();
    }
    void fullWindow(boolean release,int failures)throws Exception{
        class Peer implements ReflectorPeer {
            int step,unkeys,hangups;
            public void send(byte[] bytes)throws IOException{
                IaxFrame f=IaxFrame.parse(bytes,bytes.length);
                if(f.type==CONTROL&&f.code==UNKEY){
                    unkeys++;
                    if(failures>=1)throw new IOException("release failed");
                }
                if(f.command(HANGUP)){
                    hangups++;
                    if(failures==2)throw new IOException("logout failed");
                }
            }
            public int readFor(byte[] bytes,long wait)throws IOException{
                int n=step++;
                now++;
                if(n==2)peer.write(new short[160]);
                if(n==32){
                    if(release){
                        try{peer.release();throw new AssertionError("accepted release on full queue");}
                        catch(IOException e){assert e.getMessage().equals("IAX peer not acknowledging frames");}
                        assert !peer.ready();
                        return 0;
                    }
                    running=false;
                    return 0;
                }
                assert n<32:"reader continued after closed transmit session";
                byte[] frame=n==0?full(43,99,1,0,1,IAX,ACCEPT,new Elements().number(9,4,4).bytes()):
                    n==1?full(43,99,2,1,1,CONTROL,ANSWER,EMPTY):full(43,99,n+1,n,1,IAX,PING,EMPTY);
                System.arraycopy(frame,0,bytes,0,frame.length);return frame.length;
            }
        }
        Peer wire=new Peer();
        try{peer.run(wire);assert !release;}
        catch(IOException e){assert release&&RouteChange.retryable(e.getMessage()):e;}
        assert offline&&online&&!peer.ready()&&wire.unkeys==1&&wire.hangups==1;
    }
    static void playbackHandoff(boolean interrupted)throws Exception{
        boolean[] valid={true};
        IaxPeerTest t=new IaxPeerTest(true);
        t.guard=()->valid[0];
        short[] p=new short[160];p[0]=32124;
        t.peer.receive(p);
        valid[0]=!interrupted;
        t.guard=()->true;
        t.peer.receive(p);
        assert t.packets==0;
        t.peer.answered(IaxCodec.ULAW);
        assert t.packets==(interrupted?1:2):t.packets;
        t.peer.close();
    }
    public static void main(String[] args)throws Exception{
        playbackHandoff(false);playbackHandoff(true);
        for(boolean release:new boolean[]{true,false})for(int failures=0;failures<=2;failures++)
            new IaxPeerTest(false).fullWindow(release,failures);
        System.out.println("PASS IAX full queue during PTT release and shutdown, failed UNKEY and HANGUP, worker retired");
        for(int first:new int[]{ACCEPT,AUTHREQ,CALLTOKEN})for(int terminal:new int[]{HANGUP,REJECT,INVAL})
            for(int delay:new int[]{10,20000,30000})for(int mode=0;mode<5;mode++)
                new IaxPeerTest(false).setupEndRace(first,terminal,delay,mode);
        System.out.println("PASS 135 IAX setup read failures, pending end, expiry, failed ACK, cancellation and wrong destination");
        for(boolean established:new boolean[]{false,true})new IaxPeerTest(false).interruptQueued(established);
        System.out.println("PASS interrupted IAX timer queue suppresses AUTHREP and PONG, preserves established recovery");
        for(boolean interrupt:new boolean[]{false,true})for(boolean challenge:new boolean[]{true,false})
            new IaxPeerTest(false).cancelDuringDispatch(challenge,interrupt);
        System.out.println("PASS cancelled or interrupted IAX dispatch suppresses late authentication and answer, known peer released once");
        for(boolean packet:new boolean[]{false,true})for(int prefix:new int[]{1,7,8})
            for(boolean text:new boolean[]{false,true})new IaxPeerTest(false).expiredDeparture(packet,prefix,text);
        System.out.println("PASS 12 IAX expiry races with queued ACK, remote departure and bounded drain");
        for(boolean locked:new boolean[]{false,true})for(boolean keyed:new boolean[]{false,true})
            for(int noise:new int[]{0,1,6,7,8})new IaxPeerTest(locked).queuedSpeech(keyed,noise);
        System.out.println("PASS 20 IAX queued speech races, bounded idle drain, uninterrupted busy state and no early carrier probe");
        new IaxPeerTest(false).keyedWindow();
        System.out.println("PASS keyed IAX receive window ignores repeated KEY, concealment and unkeyed audio");
        for(boolean speech:new boolean[]{false,true})for(boolean locked:new boolean[]{false,true})
            for(boolean reply:new boolean[]{false,true}){
                new IaxPeerTest(locked).carrierLoss(speech,reply,false);
                if(reply)new IaxPeerTest(locked).carrierLoss(speech,true,true);
            }
        System.out.println("PASS IAX lost network versus responding stuck carrier, with and without speech and TX lock");
        for(int delay:new int[]{500,5000,20000,30000})for(int prefix:new int[]{1,7})
            new IaxPeerTest(true).queuedDecline(delay,prefix,false);
        for(int delay:new int[]{500,5000,19999})for(int prefix:new int[]{1,7})
            new IaxPeerTest(true).queuedDecline(delay,prefix,true);
        System.out.println("PASS queued IAX refusal behind setup ACK before retry or timeout");
        for(boolean locked:new boolean[]{false,true})for(boolean challenge:new boolean[]{false,true})
            for(boolean sleep:new boolean[]{false,true})for(boolean fail:new boolean[]{false,true})
                new IaxPeerTest(locked).unfinishedSetup(challenge,sleep,fail);
        System.out.println("PASS 16 known-peer IAX setup timeouts, one hangup and original failure preserved");
        new IaxPeerTest(true).silent(false,false);
        new IaxPeerTest(true).silent(true,false);
        new IaxPeerTest(true).silent(true,true);
        System.out.println("PASS IAX alternate after four unanswered sends, full timeout without fallback or after reply at 4999 ms");
        new IaxPeerTest(false).stalled();new IaxPeerTest(false).exercise();new IaxPeerTest(true).exercise();
        System.out.println("PASS isolated IAX peer, setup, audio, idle end, PTT lock, keepalive and teardown");
    }
}
