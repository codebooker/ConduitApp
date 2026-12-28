package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.util.concurrent.TimeUnit;

/** Wake an idle proxy without destroying its directory session. Separate
 * selectors keep the microphone writer independent of the receive wait. */
final class EchoTunnel implements Closeable {
    private final SocketChannel channel;
    private final Selector incoming,outgoing;
    private volatile boolean wake;
    private final EchoDirect.Clock elapsed;
    EchoTunnel(SocketChannel channel,EchoDirect.Clock elapsed)throws IOException{
        this.elapsed=elapsed;
        this.channel=channel;
        incoming=Selector.open();
        try{
            outgoing=Selector.open();
            try{
                channel.configureBlocking(false);
                channel.register(incoming,SelectionKey.OP_READ);
                channel.register(outgoing,SelectionKey.OP_WRITE);
            }catch(IOException|RuntimeException error){outgoing.close();throw error;}
        }catch(IOException|RuntimeException error){incoming.close();throw error;}
    }
    // The single reader supplies the absolute transaction or media
    // deadline. Also bound the wait on the local monotonic clock, even
    // if the elapsed clock stalls. A queued control frame gets first read.
    private long readDeadline,readUntil;
    void boundRead(long deadline,int ms){
        readDeadline=deadline;
        readUntil=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(ms);
    }
    // The caller has already checked for expiry. Round the remaining
    // fraction up so a quiet tunnel does not select twice per deadline.
    // Readiness and explicit wakes can still return immediately.
    static long selectorMillis(long nanos){
        return 1+TimeUnit.NANOSECONDS.toMillis(nanos-1);
    }
    // Disconnect can close either selector before select or while it wakes.
    // Report it through the same I/O path as a concurrent socket close.
    private static void awaitReady(Selector selector,long nanos)throws IOException{
        try{
            selector.select(selectorMillis(nanos));
            selector.selectedKeys().clear();
        }catch(ClosedSelectorException closed){
            ClosedChannelException failure=new ClosedChannelException();
            failure.initCause(closed);
            throw failure;
        }
    }
    private void awaitInput()throws IOException{
        long remaining=readDeadline-elapsed.now();
        long now=System.nanoTime();
        long nanos=Math.min(readUntil-now,TimeUnit.MILLISECONDS.toNanos(remaining));
        if(nanos<=0)throw new SocketTimeoutException("EchoLink proxy timeout");
        if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
        // A positive sub-millisecond remainder still permits one wait.
        // select(0) would instead wait indefinitely.
        // Preserve time already spent asleep across selector wakeups.
        readUntil=now+nanos;
        awaitReady(incoming,nanos);
    }
    void wake(){wake=true;incoming.wakeup();}
    // Owned by the reader. Rechecking a retained socket is not a stop.
    EchoPeer polling;
    void recheckPath(){incoming.wakeup();}
    final InputStream input=new InputStream(){
        public int read()throws IOException{
            byte[] b=new byte[1];return read(b,0,1)<0?-1:b[0]&255;
        }
        public int read(byte[] b,int start,int len)throws IOException{
            if(len==0)return 0;
            ByteBuffer buffer=ByteBuffer.wrap(b,start,len);
            while(true){
                if(wake){wake=false;throw new SocketTimeoutException("EchoLink proxy wake");}
                int n=take(buffer);
                if(n!=0)return n;
                if(polling!=null&&polling.pathPending())throw new SocketTimeoutException("EchoLink route check");
                awaitInput();
            }
        }
    };
    // Keep the per-frame ceiling even when the directory transaction has
    // longer to run. Android elapsed time includes sleep while OP_WRITE waits.
    void write(byte[] frame,long deadline)throws IOException{
        ByteBuffer buffer=ByteBuffer.wrap(frame);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        long end=Math.min(deadline,elapsed.now()+2000);
        boolean blocked=false;
        try{
            while(buffer.hasRemaining()){
                long left=end-elapsed.now();
                long now=System.nanoTime();
                long nanos=Math.min(until-now,TimeUnit.MILLISECONDS.toNanos(left));
                if(nanos<=0)throw new SocketTimeoutException("EchoLink proxy write expired");
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                // Sleep shortens the local deadline permanently, including
                // across partial writes and spurious selector wakeups.
                until=now+nanos;
                if(blocked){
                    awaitReady(outgoing,nanos);
                    blocked=false;
                }else{
                    blocked=channel.write(buffer)==0;
                }
            }
        }catch(IOException failure){
            // A partial frame cannot be followed by another directory command.
            channel.close();throw failure;
        }
    }
    int readNow(byte[] data,int start,int length)throws IOException{
        if(wake)return 0;
        return take(ByteBuffer.wrap(data,start,length));
    }
    // The worker alone consumes TCP. Bridge the interval from dequeue
    // through frame dispatch without locking across a blocking select.
    private boolean buffered;
    private Selector check;
    private synchronized int take(ByteBuffer buffer)throws IOException{
        int n=channel.read(buffer);
        if(n!=0)buffered=true;
        return n;
    }
    synchronized void drained(){buffered=false;}
    synchronized boolean quietForPress()throws IOException{
        if(buffered||wake||!channel.isOpen())return false;
        if(check==null){
            Selector probe=Selector.open();
            try{
                channel.register(probe,SelectionKey.OP_READ);
                check=probe;
            }finally{if(check==null)probe.close();}
        }
        check.selectedKeys().clear();
        return check.selectNow()==0;
    }
    void resume(){wake=false;}
    public synchronized void close()throws IOException{
        try(Selector readiness=check;Selector a=incoming;Selector b=outgoing;SocketChannel c=channel){}
    }
}
