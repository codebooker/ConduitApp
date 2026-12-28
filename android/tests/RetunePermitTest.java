package local.relay.voice;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** BrandMeister loopback. No microphone, voice header or outgoing speech. */
public final class RetunePermitTest extends Loop {
    volatile long elapsed=1000;
    public long elapsedTimeMs(){return elapsed;}
    public long suspendedMs(){return 0;}
    void confirmed()throws Exception{
        for(int i=0;i<200&&!online;i++)Thread.sleep(10);
        check(online);online=false;
    }
    void runCase(String timing)throws Exception{
        try(var local=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            s=local;s.setSoTimeout(7000);
            var m=new Master("N0ABC",1234567,"127.0.0.1",s.getLocalPort(),91,new byte[]{1},this);
            try{
                m.start();recv(0);send(2,new byte[4]);recv(3);send(0,new byte[0]);
                byte[] original=recv(0x901);send(0x901,original);confirmed();
                check(m.freshAck()&&m.tune(3100));
                byte[] next=recv(0x901);
                if(timing.equals("before")||timing.equals("during")){
                    m.requireAckAfter(Long.MAX_VALUE);
                    if(timing.equals("before")){elapsed+=75;m.requireAckAfter(elapsed);elapsed+=12;}
                }
                send(0x901,next);check(Arrays.equals(recv(0x902),original));
                if(timing.equals("after")||timing.equals("during")||timing.equals("same")){
                    m.requireAckAfter(Long.MAX_VALUE);
                    if(!timing.equals("same"))elapsed+=75;
                    m.requireAckAfter(elapsed);elapsed+=12;
                }
                send(0x902,original);confirmed();
                check(m.connected&&m.tg==3100&&m.unlockGroup(3100,30,false));
                boolean fresh=m.freshAck(),reserved=m.reserve();
                boolean expected=timing.equals("before")||timing.equals("normal");
                if(fresh!=expected||reserved!=expected)
                    throw new AssertionError(timing+" leave: fresh="+fresh+" reserve="+reserved);
                if(!expected){
                    elapsed+=100;
                    recv(0);send(0,new byte[0]);
                    for(int i=0;i<200&&!m.freshAck();i++)Thread.sleep(10);
                    check(m.connected&&m.tg==3100&&m.freshAck()&&m.reserve());
                }
                m.releaseGroup();
            }finally{m.disconnect();m.join(1500);}
            check(!m.isAlive()&&failure==null);
        }
    }
    public static void main(String[] args)throws Exception{
        var cases=new ArrayList<FutureTask<Void>>();
        for(String timing:List.of("after","same","during","before","normal")){
            var task=new FutureTask<Void>(()->{new RetunePermitTest().runCase(timing);return null;});
            cases.add(task);new Thread(task).start();
        }
        for(var task:cases)task.get(12,TimeUnit.SECONDS);
        System.out.println("PASS BrandMeister retune before, during, after and same-tick hold, normal switch and fresh probe");
    }
}
