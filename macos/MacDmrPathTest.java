package local.relay.voice;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

class MacDmrPathTest extends Loop {
    final BlockingQueue<String> events=new LinkedBlockingQueue<>();
    private final boolean listen;
    MacDmrPathTest(boolean listen){this.listen=listen;}
    public boolean listenOnly(){return listen;}
    public void online(){events.add("online");}
    private long elapsed;
    public long elapsedTimeMs(){return elapsed==0?Master.now():elapsed;}
    void changedPath(Destination.Network net,int step,boolean stop,boolean sleep)throws Exception{
        boolean bm=net==Destination.Network.BM;
        TgifTest hb=new TgifTest();
        InetAddress ip=InetAddress.getByName("127.0.0.1");
        try(DatagramSocket local=new DatagramSocket(0,ip)){
            s=hb.socket=local;local.setSoTimeout(1000);
            Master m=new Master("N0ABC",bm?1234567:hb.id,"127.0.0.1",local.getLocalPort(),
                net.group(91),"fixture".getBytes(),this);
            assert m.listenOnly==listen;
            var moved=new java.util.concurrent.atomic.AtomicBoolean();
            var opened=new java.util.concurrent.atomic.AtomicReference<SessionSocket>();
            m.setupPath=new MacPath.Dial(()->{
                if(m.socket!=null)opened.set(m.socket);
                if(moved.get()&&sleep){
                    elapsed=Master.now()+16001;
                    return new byte[]{1,1};
                }
                if(moved.get()&&stop)m.disconnect();
                return new byte[]{1,(byte)(moved.get()&&!stop?2:1)};
            },Master::now);
            m.resolver=host->{if(step==0)moved.set(true);return new InetAddress[]{ip};};
            try{
                m.start();
                if(step>=1){
                    if(bm)recv(0);else hb.read("RPTL",8);
                    if(step==1)moved.set(true);
                    if(bm)send(2,"abcd".getBytes());else hb.ack(12345);
                }
                if(step>=2){
                    if(bm)recv(3);else hb.read("RPTK",40);
                    if(step==2)moved.set(true);
                    if(bm)send(0,new byte[0]);else hb.ack(hb.id);
                }
                if(step>=3){
                    byte[] group=bm?recv(0x901):hb.read("RPTC",302);
                    if(step==3)moved.set(true);
                    if(bm)send(0x901,group);else hb.ack(hb.id);
                }
                if(step==4){
                    hb.read("RPTPING",11);
                    moved.set(true);
                    hb.send(java.nio.ByteBuffer.allocate(11).put("MSTPONG".getBytes()).putInt(hb.id).array());
                }
                m.join(1000);
                assert !m.isAlive()&&events.isEmpty()&&!m.connected&&!m.reserve():net+" stale setup at "+step;
                if(sleep)assert failure!=null&&(failure.contains("expired")||failure.contains("timed out")||
                    failure.startsWith("Could not reach")):failure;
                else assert stop?failure==null:"Network unavailable".equals(failure):failure;
                assert m.socket==null&&opened.get()!=null;
                var channel=SessionSocket.class.getDeclaredField("channel");
                channel.setAccessible(true);
                assert !((java.nio.channels.DatagramChannel)channel.get(opened.get())).isOpen();
                assert ((MacPath.Dial)m.setupPath).changedDefault()==(!stop&&!sleep);
                assert m.displacedLogin==(!stop&&!sleep);
                assert Arrays.equals(m.key,new byte[m.key.length]);
                local.setSoTimeout(20);
                try{local.receive(new DatagramPacket(new byte[512],512));throw new AssertionError("late login "+net+" "+step);}
                catch(SocketTimeoutException expected){}
            }finally{m.disconnect();m.join(1000);}
        }
    }
    public static void main(String[] args)throws Exception{
        for(boolean listen:new boolean[]{true,false}){
            for(var net:Destination.Network.values()){
                for(int step=0;step<=(net==Destination.Network.BM?3:4);step++){
                    new MacDmrPathTest(listen).changedPath(net,step,false,false);
                    new MacDmrPathTest(listen).changedPath(net,step,true,false);
                    new MacDmrPathTest(listen).changedPath(net,step,false,true);
                }
            }
        }
        System.out.println("PASS Mac DMR gateway replacement, cancellation and elapsed deadlines across 144 RX and PTT login cases");
    }
}
