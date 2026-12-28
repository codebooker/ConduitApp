package local.relay.voice;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

/** P25, one connected UDP peer. Only polls and unlink leave this receiver. */
final class P25Receiver {
    interface Sink extends P25Stream.Sink {
        boolean running();
        void linked();
        void heartbeat();
        void offline();
    }
    final P25 radio;
    final Sink sink;
    final P25Stream stream;
    final java.util.function.LongSupplier clock;
    P25Receiver(P25 radio,Sink sink){
        this(radio,sink,()->TimeUnit.NANOSECONDS.toMillis(System.nanoTime()));
    }
    P25Receiver(P25 radio,Sink sink,java.util.function.LongSupplier clock){
        this.radio=radio;this.sink=sink;this.clock=clock;stream=new P25Stream(radio,sink);
    }
    void run(ReflectorPeer socket)throws IOException{
        byte[] b=new byte[23];
        long seen=clock.getAsLong(),poll=seen;
        boolean linked=false;
        ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
        try{
            while(sink.running()){
                long now=clock.getAsLong();
                int n;
                boolean draining=linked&&now-seen>=30000;
                boolean probing=false;
                if(draining){
                    stream.expire(now);
                    n=expiry.next(socket,b,seen,"P25 connection timed out");
                    if(n==0)continue;
                }else{
                    if(!linked&&now-seen>=9000)throw new IOException("P25 reflector did not respond");
                    probing=linked&&stream.repairSlot(now)>=0;
                    if(linked)n=probing?socket.readNow(b):-1;
                    else n=now>=poll&&poll!=seen?socket.pendingReply(b):-1;
                }
                if(n<=0){
                    probing=false;
                    stream.expire(now);
                    if(now>=poll){socket.sendPoll(radio.poll());poll=now+(linked?5000:3000);}
                    long wait=Math.min(poll,seen+(linked?30000:9000))-now;
                    wait=Math.min(wait,stream.waitMillis(now));
                    n=socket.readUntil(b,now+wait,clock);
                }
                if(!sink.running())break;
                if(n<=0)continue;
                now=clock.getAsLong();
                if(!linked&&now-seen>=9000)throw new IOException("P25 reflector did not respond");
                if(n==11&&(b[0]&255)==0xf0){
                    if(!linked){
                        socket.checkSetupPath();
                        now=clock.getAsLong();
                        if(now-seen>=9000)throw new IOException("P25 reflector did not respond");
                    }
                    seen=now;
                    if(!linked){linked=true;poll=now+5000;sink.linked();}
                    else sink.heartbeat();
                }else if(linked){
                    P25.Frame frame=P25.parse(b,n);
                    if(frame!=null){
                        // A complete pair of nine-word bursts can be ahead
                        // of the poll. Never extend seen for voice alone.
                        if(draining&&frame.voice!=null)expiry.creditSlot(frame.type-0x62);
                        stream.fromSocket(frame,now);
                    }
                }
                // Noise and heartbeat traffic cannot defer an expired word.
                if(probing)stream.expire(now);
            }
        }finally{
            sink.offline();
            stream.end();
            if(linked)try{socket.send(radio.unlink());}catch(IOException ignored){}
        }
    }
}
