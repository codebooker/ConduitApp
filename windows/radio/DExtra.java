package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;

/** DExtra revision 1. Only link, keepalive and unlink control datagrams are emitted. */
final class DExtra {
    static final int PORT=30001;
    final Master m;
    final DPlus decoder;
    private final byte[] link=new byte[11],unlink,ping;
    DExtra(Master session,DPlus receiver){
        m=session;decoder=receiver;
        Arrays.fill(link,0,8,(byte)32);DPlus.put(link,0,m.call);
        link[8]=link[9]=(byte)m.tg;link[10]=11;
        unlink=link.clone();unlink[9]=32;unlink[10]=0;
        ping=Arrays.copyOf(link,9);ping[8]=0;
    }
    private boolean matches(byte[] data){
        for(int i=0;i<10;i++)if(data[i]!=link[i])return false;
        return true;
    }
    private void send(SessionSocket s,byte[] control)throws IOException{
        if(control!=link&&control!=ping&&control!=unlink)throw new IOException();
        s.send(control);
    }
    static boolean frameShape(byte[] b,int len){
        return b.length>=len&&((len==56&&b[4]==16)||(len==27&&b[4]==32))&&DPlus.field(b,0,4).equals("DSVT");
    }
    private void receive(byte[] b,int len){
        // The existing D-STAR voice and slow-data decoder expects two framing bytes.
        byte[] frame=new byte[len+2];System.arraycopy(b,0,frame,2,len);
        if(len==56){
            for(int offset:new int[]{20,28}){
                String route=DPlus.field(frame,offset,8);
                if(route.equals("XLX"+decoder.target.substring(3)))DPlus.put(frame,offset,decoder.target);
            }
        }
        decoder.receive(frame);
    }
    private void checkLink(long until)throws IOException{
        m.checkSetupPath();
        if(m.listener.elapsedTimeMs()>=until)throw new SocketTimeoutException("XRF setup timed out");
    }
    void run(){
        String reason="Could not load XRF directory • check internet";
        boolean linked=false;
        try{
            if(!m.listenOnly||m.cancelled)return;
            String address=m.host.equals("127.0.0.1")?m.host:XrfHosts.lookup(decoder.ref,()->!m.cancelled);
            if(address==null){reason=decoder.ref+" is missing from the XRF directory";return;}
            if(m.cancelled)return;
            reason="DExtra unavailable • check UDP 30001";
            try(SessionSocket s=new SessionSocket(InetAddress.getByName(address),m.port)){
                m.socket=s;
                long setupUntil=m.listener.elapsedTimeMs()+12000;
                m.listener.udpSocketReady();
                if(m.cancelled)return;
                byte[] b=new byte[512];
                long start=Master.now(),last=start;
                ReflectorPeer.Expiry expiry=new ReflectorPeer.Expiry();
                try{
                    checkLink(setupUntil);
                    send(s,link);
                    while(!m.cancelled){
                        long now=Master.now();
                        decoder.expire(now);
                        long loss=linked?m.lastAck+30000:start+12000;
                        int len=linked&&now>=loss?expiry.queued(s,b,m.lastAck):-1;
                        if(now>=loss&&len<0){
                            reason=linked?"XRF connection lost":decoder.ref+" did not answer • try another XRF";
                            break;
                        }
                        if(len<0){
                            if(now-last>=4000){
                                if(!linked){
                                    checkLink(setupUntil);
                                    if(Master.now()>=loss)continue;
                                }
                                send(s,linked?ping:link);last=now;
                            }
                            len=s.receive(b,decoder.deadline(last+4000,loss));
                        }
                        if(m.cancelled)break;
                        if(len<=0)continue;
                        if(len==14&&matches(b)){
                            String reply=DPlus.field(b,10,3);
                            if(reply.equals("NAK")){reason="XRF declined link • check module and access";break;}
                            if(!linked&&reply.equals("ACK")){
                                checkLink(setupUntil);
                                if(Master.now()>=loss)continue;
                                linked=true;m.connected=true;last=Master.now();m.acknowledge(last);
                                m.listener.online();
                            }
                        }else if(linked&&len==9){
                            m.acknowledge(Master.now());
                        }else if(linked&&frameShape(b,len)){
                            m.acknowledge(Master.now());receive(b,len);
                        }
                    }
                }finally{
                    if(linked)try{send(s,unlink);}catch(IOException ignored){}
                }
            }
        }catch(Master.SetupPathLost moved){reason="Network unavailable";}
        catch(IOException ignored){}
        finally{
            boolean report=!m.cancelled;m.cancelled=true;m.connected=false;m.lockGroup();m.socket=null;
            if(report)m.listener.failed(reason);
        }
    }
}
