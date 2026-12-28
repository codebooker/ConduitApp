package local.relay.voice;
import static local.relay.voice.BleMask.Edge.*;
public class BleMaskTest {
    static byte[] b(int i){return new byte[]{(byte)i};}
    public static void main(String[] args){
        for(int delay:new int[]{-1,1500,1501,5000})for(int raw=0;raw<256;raw++){
            BleMask gate=new BleMask();
            gate.initial(b(0));
            assert gate.report(b(1),10)==PRESS;
            assert gate.report(b(raw),10+delay)==LOST;
            boolean safe=delay>=0&&(raw&127)==0;
            assert !gate.held&&gate.armed==safe;
            assert gate.report(b(129),11+delay)==(safe?PRESS:NONE);
        }
        for(int prior=0;prior<256;prior++)for(int baseline=0;baseline<256;baseline++){
            BleMask gate=new BleMask();
            gate.beforeRead(b(prior));
            gate.initial(b(baseline));
            boolean safe=((prior|baseline)&127)==0;
            assert !gate.held&&gate.armed==safe;
            assert gate.report(b(129),1)==(safe?PRESS:NONE);
            assert gate.report(b(1),2)==NONE;
            assert gate.report(b(128),3)==(safe?RELEASE:NONE);
            assert gate.report(b(1),4)==PRESS;
            gate.reset();
            gate.initial(b(0));
            assert gate.armed&&!gate.held;
        }
        for(byte[] bad:new byte[][]{null,{}, {0,1}}){
            BleMask gate=new BleMask();
            gate.beforeRead(bad);gate.initial(b(0));
            assert !gate.armed&&gate.report(b(1),1)==NONE;
            gate.reset();gate.beforeRead(b(1));gate.beforeRead(b(128));gate.initial(b(0));
            assert gate.armed&&!gate.held;
        }
        System.out.println("PASS BLE 65536 notification and initial read pairs, malformed state, release and fresh press");
        for(int i=0;i<256;i++){
            BleMask m=new BleMask();
            assert m.report(b(i),0)==NONE;
            assert !m.held;
            assert m.report(b(128),1)==NONE;
            assert m.report(b(i),2)==((i&127)==1?PRESS:NONE);
            assert m.report(b(i),3)==NONE;
            assert m.report(b(0),4)==((i&127)==1?RELEASE:NONE);
            assert m.report(b(1),5)==PRESS;
            assert m.report(b(i),6)==((i&127)==1?NONE:(i&127)==0?RELEASE:LOST);
        }
        BleMask m=new BleMask();
        m.report(b(0),0);assert m.report(b(1),1)==PRESS;
        for(int i=1;i<100;i++)assert m.report(b(1|((i%2)<<7)),250*i)==NONE;
        assert m.report(b(129),26000)==NONE;
        assert m.expired(26250);
        assert m.report(b(1),26250)==LOST;
        assert m.report(b(129),26300)==NONE;
        for(byte[] bad:new byte[][]{null,{}, {0,1}}){
            m.report(b(0),27000);assert m.report(b(1),27001)==PRESS;
            assert m.report(bad,27002)==LOST;
            assert m.report(b(1),27003)==NONE;
            assert m.reset()==NONE;
        }
        System.out.println("PASS BLE neutral gate, all masks, heartbeat expiry and loss");
    }
}
