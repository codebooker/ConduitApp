package local.relay.voice;

import java.net.*;
import java.util.Arrays;
import java.util.concurrent.*;

/** Reuse only the test terminal packet codec. No microphone, media or transmit commands. */
public final class SwitchTest extends Loop {
    private final BlockingQueue<Integer> events=new LinkedBlockingQueue<>();
    private final byte[] empty=new byte[0];
    private Master client;
    @Override public boolean listenOnly(){return true;}
    @Override public void online(){events.add(client.tg);}
    @Override public void audio(int id,byte[] b){throw new AssertionError();}
    void scenario(int timeout)throws Exception{
        s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"));
        s.setSoTimeout(1800);
        client=new Master("N0XYZ",1234567,"127.0.0.1",s.getLocalPort(),91,"dummy".getBytes(),this);
        check(client.listenOnly);
        try{
            client.start();recv(0);send(2,new byte[4]);recv(3);send(0,empty);
            byte[] old=recv(0x901);send(0x901,old);check(Integer.valueOf(91).equals(events.poll(2,TimeUnit.SECONDS)));
            for(int i=0;i<(timeout!=0?1:12);i++){
                int next=i%2==0?3100:91;
                check(client.tune(next));check(!client.tune(93));
                byte[] current=recv(0x901);check(!Arrays.equals(current,old));
                send(0x901,old);send(0x901,new byte[]{1});send(0x902,current);
                if(timeout!=0){
                    if(timeout==2){
                        send(0x901,current);check(Arrays.equals(recv(0x902),old));
                        send(0x902,current);
                    }
                    client.join(6800);
                    check(!client.isAlive()&&failure!=null&&"Switch unconfirmed".equals(failure)&&RouteChange.retryable(failure)
                        &&events.isEmpty()&&!client.connected&&client.tg==91&&!client.enabled());
                    return;
                }
                s.setSoTimeout(75);
                try{recv(0x902);throw new AssertionError("Old subscription acknowledged");}catch(SocketTimeoutException expected){}
                s.setSoTimeout(1800);
                send(0x901,current);check(Arrays.equals(recv(0x902),old));
                send(0x902,current);send(0x902,new byte[]{1});
                check(events.poll(75,TimeUnit.MILLISECONDS)==null&&client.tg!=next);
                send(0x902,i%2==0?old:empty);
                check(Integer.valueOf(next).equals(events.poll(2,TimeUnit.SECONDS)));
                check(client.listenOnly&&client.connected);
                send(0x902,old);old=current;
            }
        }finally{
            client.disconnect();client.join(1200);s.close();check(!client.isAlive());
        }
    }
    void parrotAck(boolean match)throws Exception{
        s=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"));s.setSoTimeout(1800);
        client=new Master("N0XYZ",1234567,"127.0.0.1",s.getLocalPort(),91,"dummy".getBytes(),this,true);
        try{
            client.start();recv(0);send(2,new byte[4]);recv(3);send(0,empty);
            byte[] sub=recv(0x901);check(sub[0]==5);
            if(!match)sub[4]^=1;
            send(0x901,sub);
            if(match)check(Integer.valueOf(91).equals(events.poll(2,TimeUnit.SECONDS)));
            else{
                client.join(2000);
                check(!client.isAlive()&&"Subscription mismatch".equals(failure)&&!RouteChange.retryable(failure));
                check(events.isEmpty()&&!client.connected);
            }
        }finally{client.disconnect();client.join(1200);s.close();check(!client.isAlive());}
    }
    // Queue an identical old reply before the worker sends the matching
    // request. The UDP peer must see no progress until a new reply arrives.
    private void premature(boolean leave,int noise)throws Exception{
        try(DatagramSocket local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(1800);
            client=new Master("N0XYZ",1234567,"127.0.0.1",s.getLocalPort(),91,"dummy".getBytes(),this);
            class Dial extends Master.DmrDial {
                Dial(){client.super();}
                int step;
                byte[] old,next;
                @Override int receiveMedia(byte[] data,long until,long due)throws java.io.IOException{
                    try{
                        switch(step++){
                            case 0:recv(0);send(2,new byte[4]);break;
                            case 1:recv(3);send(0,empty);break;
                            case 2:old=recv(0x901);send(0x901,old);break;
                            case 3:
                                check(events.remove()==91&&client.tune(3100));
                                check(super.receiveMedia(data,until,due)==0);
                                next=old.clone();next[4]=28;next[5]=12;
                                if(!leave)queueOld(0x901,next);
                                return 0;
                            case 4:
                                check(Arrays.equals(recv(0x901),next));
                                send(0x901,next);
                                int n=super.receiveMedia(data,until,due);
                                check(n>0&&data[12]==(byte)(seq-1));
                                if(leave)queueOld(0x902,old);
                                return n;
                            case 5:
                                check(Arrays.equals(recv(0x902),old));
                                send(0x902,old);
                                int reply=super.receiveMedia(data,until,due);
                                check(reply>0&&data[12]==(byte)(seq-1));
                                return reply;
                            case 6:
                                check(events.remove()==3100&&client.tg==3100);
                                client.disconnect();return 0;
                            default:throw new AssertionError();
                        }
                    }catch(Exception e){throw new AssertionError(e);}
                    return super.receiveMedia(data,until,due);
                }
                void queueOld(int type,byte[] group)throws Exception{
                    for(int i=0;i<noise;i++)send(type,group);
                    if(noise==2)send(1,empty);
                    Thread.sleep(10);
                }
            }
            Dial dial=new Dial();client.runDmr(dial);
            if(noise==1)check(dial.step==7&&failure==null);
            else check(failure!=null&&(noise==2?failure.contains("closed"):failure.equals("Switch unconfirmed")));
            check(events.isEmpty()&&!client.connected&&!client.enabled());
        }
    }
    public static void main(String[] args)throws Exception{
        for(boolean leave:new boolean[]{false,true})for(int noise:new int[]{1,2,8})
            new SwitchTest().premature(leave,noise);
        System.out.println("PASS queued join and leave replies, explicit close and bounded backlog");
        for(int stage=0;stage<=2;stage++)new SwitchTest().scenario(stage);
        new SwitchTest().parrotAck(false);
        new SwitchTest().parrotAck(true);
        System.out.println("PASS RX-only UDP switching, stale and malformed replies, both ACK timeouts, private Parrot ID and worker shutdown");
    }
}
