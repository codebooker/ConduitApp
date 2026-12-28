package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;

/** One connected UDP peer. The network thread owns reads and cleanup.
 * A pending wakeup survives until select, even when tune comes just before it. */
final class SessionSocket implements AutoCloseable, ReflectorPeer {
    // Use only an address returned by this lookup, including its current scope.
    static java.util.List<InetAddress> candidates(InetAddress[] answers,InetAddress preferred){
        int index=preferred==null?-1:java.util.Arrays.asList(answers).indexOf(preferred);
        if(index>0){
            answers=answers.clone();
            InetAddress first=answers[index];
            System.arraycopy(answers,0,answers,1,index);
            answers[0]=first;
        }
        return candidates(answers);
    }
    static java.util.List<InetAddress> candidates(InetAddress[] answers){
        java.util.List<InetAddress> paths=new java.util.ArrayList<>(3);
        if(answers.length==0)return paths;
        paths.add(answers[0]);
        // Keep the OS preference, then give the other IP family a turn.
        for(InetAddress address:answers){
            if((address instanceof Inet4Address)!=(answers[0] instanceof Inet4Address)){
                paths.add(address);
                break;
            }
        }
        for(InetAddress address:answers){
            if(!paths.contains(address))paths.add(address);
            if(paths.size()==3)break;
        }
        return paths;
    }
    private final DatagramChannel channel;
    final InetAddress localAddress;
    final InetAddress remoteAddress;
    private final Selector selector;
    private ByteBuffer input;
    // The IAX caller supplies a connected channel and arbitrates a
    // concurrent remote hangup itself. Other protocols use the selector.
    private final boolean reportToReader;
    private volatile boolean outputFailed;
    boolean outputFailed(){return outputFailed;}
    static void checkInterrupted()throws java.io.InterruptedIOException{
        if(Thread.currentThread().isInterrupted())
            throw new java.io.InterruptedIOException("Network session interrupted");
    }
    private void checkOutput()throws SocketException{
        if(reportToReader&&outputFailed)throw new SocketException("UDP output failed");
    }
    SessionSocket(InetAddress address,int port)throws IOException{
        this(DatagramChannel.open(),new InetSocketAddress(address,port));
    }
    SessionSocket(DatagramChannel connected)throws IOException{
        this(connected,null);
    }
    private SessionSocket(DatagramChannel transport,InetSocketAddress peer)throws IOException{
        channel=transport;reportToReader=peer!=null;
        try{
            checkInterrupted();
            if(peer!=null)channel.connect(peer);
            if(!channel.isConnected())throw new IOException("UDP peer unavailable");
            localAddress=channel.socket().getLocalAddress();
            remoteAddress=channel.socket().getInetAddress();
            channel.configureBlocking(false);
            selector=Selector.open();
            try{channel.register(selector,SelectionKey.OP_READ);}
            catch(IOException|RuntimeException failure){selector.close();throw failure;}
        }catch(IOException|RuntimeException failure){channel.close();throw failure;}
    }
    public void wake(){selector.wakeup();}
    public void send(byte[] packet)throws IOException{
        try{
            if(channel.write(ByteBuffer.wrap(packet))!=packet.length)throw new IOException("Network output busy");
        }catch(IOException failure){
            // The microphone and selector run on different threads. Preserve
            // the failure across an earlier wake and still allow cleanup sends.
            outputFailed=true;
            if(reportToReader)wake();
            throw failure;
        }
    }
    int receive(byte[] buffer,long deadline)throws IOException{
        return readFor(buffer,deadline-Master.now());
    }
    // DatagramChannel silently truncates. Keep one extra byte so no parser
    // can mistake the prefix of an oversized datagram for a complete frame.
    private int readPacket(byte[] buffer,int unavailable)throws IOException{
        if(input==null||input.capacity()<=buffer.length)input=ByteBuffer.allocate(buffer.length+1);
        input.clear();
        input.limit(buffer.length+1);
        if(channel.receive(input)==null)return unavailable;
        int size=input.position();
        if(size>buffer.length)return 0;
        System.arraycopy(input.array(),0,buffer,0,size);
        return size;
    }
    public int readNow(byte[] buffer)throws IOException{
        checkOutput();
        checkInterrupted();
        return readPacket(buffer,-1);
    }
    public int readFor(byte[] buffer,long wait)throws IOException{
        checkOutput();
        checkInterrupted();
        if(wait<=0)return 0;
        int ready=selector.select(wait);
        // Both an explicit tune wake and an interrupt can return zero.
        // Only the tune wake may advance the current session's timers.
        checkOutput();
        checkInterrupted();
        if(ready==0)return 0;
        selector.selectedKeys().clear();
        return readPacket(buffer,0);
    }
    public void close(){
        try{channel.close();}catch(IOException ignored){}
        try{selector.close();}catch(IOException ignored){}
    }
}
