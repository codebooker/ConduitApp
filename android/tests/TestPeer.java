package local.relay.voice;

import java.io.IOException;
import java.net.*;

final class TestPeer implements ReflectorPeer {
    static void run(IaxLink link,DatagramSocket socket){
        link.run(()->socket,s->link.peer.run(new TestPeer(s)));
    }
    final DatagramSocket socket;
    int timeout;
    TestPeer(DatagramSocket socket){
        if(!socket.isConnected())throw new IllegalArgumentException();
        this.socket=socket;
    }
    public void send(byte[] data)throws IOException{socket.send(new DatagramPacket(data,data.length));}
    public int readFor(byte[] buffer,long milliseconds)throws IOException{
        if(milliseconds<=0)return 0;
        if(milliseconds!=timeout)socket.setSoTimeout(timeout=Math.toIntExact(milliseconds));
        DatagramPacket packet=new DatagramPacket(buffer,buffer.length);
        try{socket.receive(packet);}catch(SocketTimeoutException idle){return 0;}
        return packet.getLength();
    }
}
