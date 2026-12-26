package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.channels.*;
import java.util.Arrays;

/** Short-lived directory registration on the same selector as both UDP channels.
 * Never leave a writer alive after the session begins logging out. */
final class EchoRegistration implements AutoCloseable {
    private final EchoRefresh schedule;
    private final InetSocketAddress address;
    private final InetAddress mediaSource;
    private final String call;
    private final byte[] secret;
    private final java.util.function.BooleanSupplier running;
    private SocketChannel socket;
    private ByteBuffer request;
    private final ByteBuffer reply=ByteBuffer.allocate(2);
    private long timeout;
    EchoRegistration(long start,InetSocketAddress address,InetAddress mediaSource,String call,byte[] secret,
                     java.util.function.BooleanSupplier running){
        this.running=running;
        this.mediaSource=mediaSource;
        this.schedule=new EchoRefresh(start);this.address=address;this.call=call;this.secret=secret;
    }
    long deadline(){return socket==null?schedule.deadline():timeout;}
    void tick(Selector selector,long now)throws IOException{
        // Poll queued media control and directory replies before timing out.
        if(socket!=null)return;
        if(!running.getAsBoolean()||!schedule.due(now))return;
        try{
            reply.clear();
            request=ByteBuffer.wrap(EchoDirectory.command(call,EchoDirectory.Status.BUSY,secret));
            socket=SocketChannel.open();
            socket.configureBlocking(false);
            timeout=now+15000;
            boolean connected=socket.connect(address);
            socket.register(selector,connected?SelectionKey.OP_WRITE:SelectionKey.OP_CONNECT,this);
        }catch(IOException error){finish(now,error);}
    }
    void expire(long now)throws IOException{
        if(socket==null||now<timeout)return;
        // A stall after the readiness snapshot can leave the final byte
        // queued. Only read a submitted command, never wait or write here.
        if(request==null){
            try{socket.read(reply);}
            catch(IOException error){finish(now,error);return;}
            if(!reply.hasRemaining()){decision(now);return;}
        }
        finish(now,new SocketTimeoutException("EchoLink registration timed out"));
    }
    void ready(SelectionKey key,long now)throws IOException{
        if(key.channel()!=socket||!key.isValid())return;
        boolean complete=false;
        try{
            if(key.isConnectable()&&socket.finishConnect())key.interestOps(SelectionKey.OP_WRITE);
            if(key.isWritable()){
                // A new TCP socket follows the current default network. After a
                // handoff it may no longer match the still-live UDP channels.
                // Let the normal refresh backoff handle a temporary mismatch.
                if(now>=timeout)throw new SocketTimeoutException("EchoLink registration timed out");
                if(!mediaSource.equals(socket.socket().getLocalAddress()))
                    throw new SocketException("EchoLink directory route changed");
                // Cancellation wakes the selector but a writable key can
                // still be in this pass. Retire the outstanding writer
                // before logout, leaving submitted replies readable.
                if(!running.getAsBoolean()){close();return;}
                socket.write(request);
                if(!request.hasRemaining()){
                    wipe();key.interestOps(SelectionKey.OP_READ);
                }
            }
            if(key.isReadable()){
                if(socket.read(reply)<0)throw new EOFException("EchoLink directory disconnected");
                complete=!reply.hasRemaining();
            }
        }catch(IOException error){finish(now,error);return;}
        if(complete)decision(now);
    }
    private void decision(long now)throws IOException{
        finish(now,EchoDirectory.accepted(reply.array())?null:new EchoDirectory.Rejected());
    }
    private void finish(long now,IOException error)throws IOException{
        close();schedule.done(now,error);
    }
    private void wipe(){
        if(request!=null){Arrays.fill(request.array(),(byte)0);request=null;}
    }
    public void close()throws IOException{
        wipe();
        SocketChannel old=socket;socket=null;
        if(old!=null)old.close();
    }
}
