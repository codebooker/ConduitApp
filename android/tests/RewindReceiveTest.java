package local.relay.voice;

import java.util.*;

/** In-memory receive frames. No sockets, codecs, timers or radio input. */
public final class RewindReceiveTest implements Master.Listener {
    final List<Integer> seen=new ArrayList<>();
    final Master m=new Master("N0ABC",1234567,"127.0.0.1",0,91,new byte[]{0},this);
    @Override public boolean listenOnly(){return true;}
    @Override public void online(){throw new AssertionError();}
    int missing;
    @Override public void audio(int id,byte[] data,int skipped){missing+=skipped;audio(id,data);}
    @Override public void audio(int id,byte[] data){seen.add(data==null?-id:id);}
    @Override public void failed(String reason){throw new AssertionError(reason);}
    static byte[] header(int group,int from){
        return new byte[]{0,0,4,0,0,(byte)group,(byte)(from>>16),(byte)(from>>8),(byte)from,0,0,0};
    }
    void check(boolean timeout){
        assert m.listenOnly&&m.getState()==Thread.State.NEW;
        int first=2345678;
        byte[] burst=new byte[27];
        m.voice(0x911,1,header(91,first));
        m.voice(0x920,-2,burst);
        m.voice(0x920,-1,burst);
        if(timeout){
            m.expireReceive(Master.now()+1500);
            m.voice(0x920,0,burst);
            assert seen.equals(List.of(first,first,-first)):"post-timeout tail "+seen;
        }else{
            m.voice(0x920,-1,burst);
            m.voice(0x920,-2,burst);
            m.voice(0x920,0,burst);
            assert seen.equals(List.of(first,first,first)):"sequence wrap "+seen;
        }
    }
    void recovery(){
        int a=2345678,b=3456789;
        byte[] burst=new byte[27];
        m.voice(0x911,0,header(91,a));
        m.expireReceive(Master.now()+1500);
        m.voice(0x920,1,burst);
        assert seen.isEmpty();
        m.voice(0x911,2,header(91,a));
        m.voice(0x920,Integer.MAX_VALUE,burst);
        m.voice(0x920,Integer.MIN_VALUE,burst);
        m.voice(0x920,Integer.MAX_VALUE,burst);
        m.expireReceive(Master.now()+1500);
        m.expireReceive(Master.now()+1600);
        m.voice(0x920,0,burst);
        m.voice(0x912,1,header(91,a));
        m.voice(0x911,2,header(92,b));
        m.voice(0x920,3,burst);
        assert seen.equals(List.of(a,a,-a));
        m.voice(0x911,4,header(91,b));
        m.voice(0x920,5,burst);
        m.voice(0x912,6,header(91,b));
        assert seen.equals(List.of(a,a,-a,b,-b));
        assert m.listenOnly&&m.getState()==Thread.State.NEW;
    }
    public static void main(String[] args){
        RewindReceiveTest loss=new RewindReceiveTest();
        loss.m.voice(0x911,1,header(91,2345678),100);
        loss.m.voice(0x920,71,new byte[27],120);
        loss.m.voice(0x920,74,new byte[27],300);
        loss.m.voice(0x920,73,new byte[27],310);
        loss.m.expireReceive(560);
        assert loss.seen.size()==3&&loss.missing==1:loss.seen+" skipped "+loss.missing;
        RewindReceiveTest local=new RewindReceiveTest();
        int self=Destination.PRIVATE+1234567;
        assert Destination.self(self,1234567)&&!Destination.self(self,1234568);
        for(int n:new int[]{1234567,Destination.TGIF+1234567,-103})assert !Destination.self(n,1234567);
        assert !local.m.tune(self)&&local.m.tg==91;
        try{
            new Master("N0ABC",1234567,"127.0.0.1",0,self,new byte[]{0},local);
            throw new AssertionError("own ID accepted");
        }catch(Destination.OwnId expected){assert Destination.OWN_ID.equals(expected.getMessage());}
        new RewindReceiveTest().check(true);
        new RewindReceiveTest().check(false);
        new RewindReceiveTest().recovery();
        System.out.println("PASS DMR expired call and header isolation, new speaker recovery and unsigned sequence wrap");
    }
}
