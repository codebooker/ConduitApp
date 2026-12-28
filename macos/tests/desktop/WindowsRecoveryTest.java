package local.relay.voice;

import java.util.*;
import java.io.IOException;
import java.nio.channels.spi.SelectorProvider;

public class WindowsRecoveryTest {
    static void routes()throws Exception{
        String node="12345",host=AslRoute.name(node)+".";
        for(boolean absent:new boolean[]{true,false}){
            var stages=new ArrayList<String>();
            var dns=new AslDirectory((name,type,running)->{
                stages.add(type);
                if(type.equals("A")){
                    assert name.equals(AslRoute.name(node));
                    return Collections.frequency(stages,type)==1?List.of():List.of("192.0.2.4");
                }
                assert name.equals(AslRoute.query(node));
                if(!stages.contains("A"))return absent?List.of():List.of("1 1 4569 "+host);
                return List.of("5 0 4569 "+host,"1 2 4588 "+host);
            });
            var target=AslResolver.resolve(node,()->true,dns);
            assert target.getPort()==4588&&target.getAddress().getHostAddress().equals("192.0.2.4");
            assert stages.equals(absent?List.of("SRV","SRV","A","A","SRV"):List.of("SRV","A","A","SRV")):stages;
        }
        for(String bad:List.of("1 1 4569 wrong.example.","2 0 0 "+host,"1 2 70000 "+host,"malformed")){
            try{AslDirectory.ports(node,List.of(bad));throw new AssertionError();}catch(IOException expected){}
        }
    }
    static void partial(){
        for(boolean enabled:new boolean[]{false,true})for(int length=1;length<160;length++){
            var signal=new RadioSignal();var raw=new short[160];var mask=new byte[20];
            Arrays.fill(raw,Short.MAX_VALUE);Arrays.fill(raw,0,length,(short)1200);
            int repaired=length/3;
            for(int i=0;i<repaired;i++){mask[i/8]|=1<<(i%8);raw[i]=30000;}
            var out=Session.mixed(signal,new ReceiveLevel(),raw,mask,enabled,length);
            assert out.length==length&&Session.pcm(out,0).length==2*length;
            signal.finishAudio();signal.finishAudio();
            assert signal.highest==1200&&signal.filledMs()==repaired/8;
            assert RadioSignal.original(signal.averages())==1200;
        }
    }
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        assert SelectorProvider.provider().getClass().getSimpleName().equals("WindowsSelectorProvider");
        assert Math.abs(Session.sleepMillis()-Session.sleepMillis())<200;
        routes();partial();
        var tail=new Session.VoiceTail();
        for(int size:new int[]{160,320,480,640,800}){
            short[] prior=new short[size],first=new short[size],second=new short[size];
            for(int i=0;i<size;i++)prior[i]=(short)(4000*Math.cos(2*Math.PI*i/40));
            tail.apply(prior,false);tail.apply(first,true);tail.apply(second,true);
            assert first[0]==prior[size-1]&&first[size-1]==0;
            for(int i=320;i<size;i++)assert first[i]==0;
            assert Arrays.equals(second,new short[size]);
            tail.apply(prior,false);tail.clear();tail.apply(second,true);
            assert Arrays.equals(second,new short[size]);
        }
        System.out.println("PASS single tapered repair across five frame lengths, no repeat or cross-caller audio");
        System.out.println("PASS Windows service refresh after address loss, native sleep clock and 318 partial IAX blocks");
    }
}
