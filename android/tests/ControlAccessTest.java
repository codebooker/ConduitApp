package local.relay.voice;
import static local.relay.voice.ControlAccess.Edge.*;

final class ControlAccessTest {
    public static void main(String[] args){
        assert !ControlAccess.showAudioAction(true,true,false,false,"");
        assert !ControlAccess.showAudioAction(true,true,true,true,"screen");
        assert ControlAccess.showAudioAction(true,true,true,false,"");
        for(String source:new String[]{"side","ble","motorola"})
            assert ControlAccess.showAudioAction(true,true,true,true,source);
        assert ControlAccess.showAudioAction(false,false,false,false,"");
        assert !ControlAccess.showAudioAction(true,false,true,true,"screen");
        String xp="XP8800",maker="Sonimtech",ptt="KEYCODE_PTT";
        assert ControlAccess.xp8UntimedPtt(maker,xp,ptt,0,-1,0,0);
        assert !ControlAccess.xp8UntimedPtt(maker,xp,"KEYCODE_SOS",0,-1,0,0);
        assert !ControlAccess.xp8UntimedPtt(maker,"RS60",ptt,0,-1,0,0);
        assert !ControlAccess.xp8UntimedPtt(maker,xp,ptt,0,-1,2,3);
        assert !ControlAccess.xp8UntimedPtt(maker,xp,ptt,0,1,0,0);
        ControlAccess.KeyHistory xpKeys=new ControlAccess.KeyHistory();
        xpKeys.interrupt(50);
        assert !xpKeys.sideDown(0,0,100);
        assert xpKeys.releaseSide(0,0,101);
        assert xpKeys.sideDown(102,0,102);
        assert xpKeys.releaseSide(0,0,3102);
        assert xpKeys.sideDown(3103,0,3103);
        xpKeys.interrupt(3200);
        assert !xpKeys.allowSideCopy();
        assert xpKeys.releaseSide(0,0,3300);
        assert xpKeys.sideDown(3301,0,3301);
        System.out.println("PASS XP8 protected MCX untimed press, release, interruption and re-key");
        for(int bits=0;bits<32;bits++){
            boolean ready=(bits&1)!=0,visible=(bits&2)!=0,focus=(bits&4)!=0;
            boolean menu=(bits&8)!=0,background=(bits&16)!=0;
            boolean actual=ControlAccess.allowed(ready,visible,focus,menu,background);
            if(!ready||menu)assert !actual;
            else if(visible)assert actual==focus;
            else assert actual==background;
        }
        System.out.println("PASS 32 control access states across focus, overlays, readiness and background use");
        for(String source:new String[]{"motorola","ble","side","screen","mapped",""}){
            assert !ControlAccess.backgroundRadio(false,false,source);
            assert ControlAccess.backgroundRadio(true,false,source);
            boolean background=ControlAccess.backgroundRadio(true,true,source);
            boolean locked=ControlAccess.allowed(true,false,false,false,background);
            assert locked==java.util.Set.of("motorola","side","ble").contains(source);
            assert !ControlAccess.allowed(true,false,false,true,background);
            assert !ControlAccess.allowed(false,false,false,false,background);
            ControlAccess.Switch button=new ControlAccess.Switch();
            assert button.change(true,locked)==(locked?PRESS:IGNORE);
            assert button.change(true,true)==IGNORE;
            assert button.change(false,true)==(locked?RELEASE:IGNORE);
            assert button.change(true,true)==PRESS;
            assert button.change(false,locked)==(locked?RELEASE:CANCEL);
        }
        System.out.println("PASS locked private Parrot Motorola, BLE and side press, duplicate, release and screen transitions");
        ControlAccess.KeyHistory keys=new ControlAccess.KeyHistory();
        for(int i=0;i<7;i++){
            assert !keys.fresh(i,0,500)&&!keys.fresh(i,501,500);
            assert keys.fresh(i,500,500)&&!keys.fresh(i,500,510);
            assert !keys.fresh(i,499,520)&&!keys.fresh(i,501,1502);
            assert keys.fresh(i,502,1502);
        }
        keys.interrupt(2000);
        for(int i=0;i<7;i++){
            assert !keys.fresh(i,1999,2001);
            assert !keys.fresh(i,2000,2001);
            assert keys.fresh(i,2001,2001)&&!keys.fresh(i,2001,2002);
        }
        System.out.println("PASS key event age, duplicate, interrupted, future and independent assignment checks");
        for(int slot=0;slot<7;slot++){
            ControlAccess.KeyHistory reordered=new ControlAccess.KeyHistory();
            reordered.released(slot,3000);
            reordered.released(slot,2999);
            assert !reordered.fresh(slot,2999,3002)&&!reordered.fresh(slot,3000,3002);
            assert reordered.fresh((slot+1)%7,2999,3002);
            assert reordered.fresh(slot,3001,3002);
        }
        System.out.println("PASS release before down rejects stale gestures independently for SIDE and six assignments");
        for(int delay=1;delay<=1000;delay++){
            long start=1000,up=1050,next=1051,delivery=up+delay;
            ControlAccess.KeyHistory queued=new ControlAccess.KeyHistory();
            assert queued.sideDown(start,0,start);
            assert queued.releaseSide(start,up,delivery);
            assert queued.sideDown(next,0,delivery+1):"fresh press lost behind delayed release "+delay;
            assert queued.sideDownTime()==next;
            assert !queued.releaseSide(start,up,delivery+2);
            assert queued.sideDownTime()==next;
            assert queued.releaseSide(next,delivery+3,delivery+3);
            assert queued.sideDownTime()==0;
            for(int guard=0;guard<6;guard++){
                ControlAccess.KeyHistory blocked=new ControlAccess.KeyHistory();
                assert blocked.sideDown(start,0,start);
                if(guard==0)blocked.interrupt(next);
                assert blocked.releaseSide(guard==1?0:guard==2?start-1:start,
                    guard==1?0:guard==3?delivery+5:up,delivery);
                assert !blocked.sideDown(guard==4?up:guard==5?start:next,0,delivery+1);
                assert !blocked.allowSideCopy();
            }
        }
        System.out.println("PASS 1000 queued SIDE re-keys, duplicate releases and 6000 interrupted or ambiguous edges");
        for(int delay=1;delay<=1000;delay++)for(boolean queued:new boolean[]{false,true}){
            ControlAccess.KeyHistory history=new ControlAccess.KeyHistory();
            long start=2000,up=2050,delivery=up+delay;
            history.interrupt(start+20);
            assert !history.sideDown(start,0,start+21)&&!history.allowSideCopy();
            assert history.releaseSide(start,up,delivery);
            long next=queued?up+1:delivery+1;
            assert history.sideDown(next,0,delivery+1):"lost fresh SIDE after rejected hold "+delay;
            assert !history.releaseSide(start,up,delivery+2):"duplicate stopped new SIDE "+delay;
            assert history.releaseSide(next,delivery+3,delivery+3);
            assert !history.sideDown(start,0,delivery+4)&&!history.allowSideCopy();
        }
        System.out.println("PASS 2000 fresh SIDE holds after rejected presses, delayed and duplicate releases");
        for(int kind=0;kind<5;kind++){
            ControlAccess.KeyHistory blocked=new ControlAccess.KeyHistory();
            blocked.interrupt(100);
            assert !blocked.sideDown(90,0,101);
            if(kind==0)blocked.interrupt(130);
            // An exact release cannot supersede a more recent interruption.
            // Missing, mismatched, inverted or future times still stop through dispatch.
            assert blocked.releaseSide(kind==1?0:kind==2?91:90,kind==1?0:kind==3?89:kind==4?151:110,150);
            assert !blocked.sideDown(125,0,151)&&!blocked.allowSideCopy();
            assert blocked.sideDown(152,0,152);
            assert blocked.releaseSide(0,0,153);
        }
        ControlAccess.KeyHistory bounded=new ControlAccess.KeyHistory();
        bounded.interrupt(100);
        assert !bounded.sideDown(90,0,101)&&bounded.releaseSide(90,110,120);
        for(int n=0;n<4;n++){
            long down=130+n*10;
            assert bounded.sideDown(down,0,down);
            assert !bounded.releaseSide(90,110,down+1);
            assert bounded.releaseSide(down,down+2,down+2);
        }
        assert bounded.sideDown(180,0,180)&&bounded.releaseSide(90,110,181);
        ControlAccess.KeyHistory side=new ControlAccess.KeyHistory();
        for(int i=0;i<1000;i++){
            long t=5000L*i+1000;
            assert side.sideDown(t,0,t);
            assert side.releaseSide(t,t+20,t+21);
            assert side.sideDown(t+25,0,t+26);
            assert !side.releaseSide(t,t+20,t+27);
            assert !side.releaseSide(t,t+20,t+30);
            assert side.releaseSide(t+25,t+31,t+31);
            assert side.releaseSide(t+25,t+31,t+32);
        }
        System.out.println("PASS 1000 rapid re-keys with duplicate old releases and genuine terminal events");
        for(int trial=0;trial<1000;trial++){
            ControlAccess.KeyHistory history=new ControlAccess.KeyHistory();
            long base=trial*100L+1;
            for(int n=0;n<5;n++){
                long t=base+10*n;
                assert history.sideDown(t,0,t);
                assert history.releaseSide(t,t+5,t+5);
            }
            long start=base+50;
            history.interrupt(start);
            assert !history.sideDown(start,0,start+1);
            for(int n=4;n>=0;n--){
                long t=base+10*n;
                // Still stop an untimed hold, but don't clear the rejection.
                assert history.releaseSide(t,t+5,start+2);
                assert !history.allowSideCopy();
            }
            assert history.releaseSide(start,start+4,start+4);
            assert history.allowSideCopy();
            assert history.sideDown(start+5,0,start+5);
            assert !history.releaseSide(base+10,base+15,start+6);
            // Outside the bounded history, favor stopping over guessing.
            assert history.releaseSide(base,base+5,start+7);
            assert !history.sideDown(start+5,0,start+8);
            assert history.releaseSide(0,0,start+9)&&history.allowSideCopy();
        }
        System.out.println("PASS 1000 interrupted SIDE gestures, reordered copies, history eviction and untimed stops");
        for(int trial=0;trial<1000;trial++){
            ControlAccess.KeyHistory history=new ControlAccess.KeyHistory();
            long t=trial*100L+10;
            assert history.sideDown(t,0,t);
            history.interrupt(t+1);
            history.interrupt(t+2);
            assert !history.allowSideCopy();
            assert history.releaseSide(t-5,t-2,t+3)&&!history.allowSideCopy();
            if(trial%2==0){
                assert history.releaseSide(t,t+4,t+4)&&history.allowSideCopy();
                assert history.sideDown(t+5,0,t+5);
                assert !history.releaseSide(t,t+4,t+6);
            }else{
                // The local UP was missed. A fresh timed down still works.
                assert history.sideDown(t+5,0,t+5);
            }
            assert history.releaseSide(t+5,t+7,t+7);
            assert history.sideDown(t+8,0,t+8);
            assert !history.releaseSide(t+5,t+7,t+9);
        }
        System.out.println("PASS 1000 interrupted active SIDE presses, stale releases and fresh re-keys");
        for(int delay=1;delay<=1000;delay++){
            ControlAccess.KeyHistory h=new ControlAccess.KeyHistory();
            long previous=1000,up=1040;
            assert h.sideDown(previous,0,previous);
            assert h.releaseSide(previous,up,up);
            // Android key timestamps have millisecond resolution. A second
            // down can share the prior UP's tick, including during recovery.
            h.interrupt(up);
            assert !h.sideDown(up,0,up+delay);
            assert h.releaseSide(previous,up,up+delay);
            assert !h.allowSideCopy():"duplicate UP enabled interrupted Sonim copy";
            assert h.releaseSide(up,up+delay,up+delay)&&h.allowSideCopy();
            assert h.sideDown(up+delay+1,0,up+delay+1);
        }
        System.out.println("PASS 1000 same-tick RS60 transitions with delayed UP after interruption");
        ControlAccess.KeyHistory interrupted=new ControlAccess.KeyHistory();
        assert interrupted.sideDown(10,0,10);
        interrupted.interrupt(20);
        assert !interrupted.sideDown(18,0,21);
        assert interrupted.releaseSide(10,15,22)&&!interrupted.allowSideCopy();
        assert interrupted.releaseSide(18,23,23)&&interrupted.allowSideCopy();
        int touch=ControlAccess.KeyHistory.SCREEN;
        for(int i=1;i<=1000;i++){
            long t=i*5000L;
            keys.interrupt(t);
            assert !keys.fresh(touch,t-1,t+2)&&!keys.fresh(touch,t,t+2);
            assert keys.fresh(touch,t+1,t+2)&&!keys.fresh(touch,t+1,t+3);
            keys.released(touch,t+5);
            assert !keys.fresh(touch,t+4,t+6)&&!keys.fresh(touch,t+5,t+6);
            assert keys.fresh(touch,t+6,t+7);
            assert !keys.fresh(touch,t+8,t+1009)&&!keys.fresh(touch,t+1010,t+1009);
            for(int slot=0;slot<touch;slot++){
                assert !keys.fresh(slot,t,t+2);
                assert keys.fresh(slot,t+1,t+2);
            }
        }
        System.out.println("PASS 1000 touch interruption, duplicate, release, stale and independent hardware cycles");
        ControlAccess.Switch sw=new ControlAccess.Switch();
        assert sw.change(false,true)==IGNORE;
        assert sw.change(true,false)==IGNORE;
        assert sw.change(true,true)==IGNORE;
        assert sw.change(false,true)==IGNORE;
        assert sw.change(true,true)==PRESS;
        assert sw.change(true,false)==IGNORE;
        assert sw.change(false,false)==CANCEL;
        assert sw.change(false,true)==IGNORE;
        assert sw.change(true,true)==PRESS;
        assert sw.change(false,true)==RELEASE;
        assert sw.change(true,true)==PRESS;
        sw.clear();
        assert sw.change(false,true)==IGNORE;
        assert sw.change(true,true)==PRESS;
        assert sw.change(false,false)==CANCEL;
        System.out.println("PASS rejected holds, duplicate events, release during setup and reconnect reset");
    }
}
