package local.relay.voice;

import java.net.*;
import java.io.*;
import java.util.*;

final class TestPeer implements ReflectorPeer {
    final DatagramSocket socket;
    TestPeer(DatagramSocket socket){this.socket=socket;}
    public void send(byte[] b)throws IOException{socket.send(new DatagramPacket(b,b.length));}
    public int readFor(byte[] b,long ms)throws IOException{
        if(ms<=0)return 0;
        socket.setSoTimeout((int)ms);
        DatagramPacket p=new DatagramPacket(b,b.length);
        try{socket.receive(p);return p.getLength();}catch(SocketTimeoutException e){return 0;}
    }
    public static void main(String[] args)throws Exception{
        var tid=new BleMask();tid.tid=true;
        assert tid.report(new byte[]{1},1)==BleMask.Edge.NONE;
        assert tid.report(new byte[]{0},2)==BleMask.Edge.NONE;
        assert tid.report(new byte[]{1},3)==BleMask.Edge.PRESS;
        assert tid.report(new byte[]{0},4)==BleMask.Edge.RELEASE;
        assert tid.report(new byte[]{1},5)==BleMask.Edge.PRESS;
        assert tid.report(new byte[]{2},6)==BleMask.Edge.LOST;
        System.out.println("PASS TID-MIC arming, release and loss");
        System.loadLibrary("relay");
        int result=Hotkey.bind(32);
        if(result==0){
            try{
                var conflict=new java.util.concurrent.FutureTask<Integer>(()->Hotkey.bind(32));
                new Thread(conflict).start();
                assert conflict.get()!=0;
                System.out.println("PASS Ctrl+Alt+Space registration and competing registration rejection");
            }finally{Hotkey.unbind();}
        }else System.out.println("Ctrl+Alt+Space already reserved: "+result);
        var hosts=new M17Hosts(TestPeer.class.getResourceAsStream("/m17.tsv"));
        assert !hosts.entries.isEmpty();
        try(var server=new DatagramSocket(0,InetAddress.getLoopbackAddress());
            var peer=new SessionSocket(server.getLocalAddress(),server.getLocalPort())){
            server.setSoTimeout(1500);
            peer.send(new byte[]{1,2});
            DatagramPacket p=new DatagramPacket(new byte[20],20);
            server.receive(p);
            server.send(p);
            byte[] b=new byte[55];
            assert peer.readFor(b,1000)==2&&b[1]==2;
            assert peer.readNow(b)==-1;
        }
        try(var enc=new Codec2(false,true);var dec=new Codec2(false,false)){
            assert dec.decode(enc.encode(new short[320])).length==320;
        }
        for(boolean star:new boolean[]{true,false}){
            long tx=Parrot.create(star),rx=star?Main.starDecoder():Main.newDecoder();
            try{
                byte[] bits=Parrot.encode(tx,new short[star?320:960]);
                assert bits.length==(star?9:27);
                assert (star?Main.starFrame(rx,bits):Main.chunk(rx,bits)).length==(star?160:480);
            }finally{Parrot.free(tx);if(star)Main.freeStar(rx);else Main.freeDecoder(rx);}
        }
        for(boolean nx:new boolean[]{true,false}){
            try(var tx=new YsfVoice(true,nx);var rx=new YsfVoice(false,nx)){
                int words=nx?4:5;
                assert rx.decode(tx.microphone(new short[320*words])).length==160*words;
            }
        }
        try(var tx=new Imbe(true);var rx=new Imbe(false);var gsm=new GsmVoice()){
            assert rx.decode(tx.microphone(new short[320])).length==160;
            assert gsm.decode(gsm.encode(new short[640])).length==640;
        }
        System.out.println("PASS native Windows DMR, D-STAR, NXDN, YSF, P25 and GSM codec round trips");
        System.out.println("PASS desktop UDP, 1600 codec and "+hosts.entries.size()+" M17 listings");
    }
}

final class DesktopTest {public static void main(String[] args)throws Exception{TestPeer.main(args);}}
