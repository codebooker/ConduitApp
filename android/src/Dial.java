package local.relay.voice;
import android.os.*;
import android.media.*;
import android.util.Log;

final class Dial {
    static final int SCO=Audio.headsetStream();
    static final int MOTOROLA=0, ALWAYS=1, OFF=2;
    static final String[] VOICES={"Motorola only","Always","Off"};
    int voice=MOTOROLA;
    final Main ui;
    final Handler h=new Handler(Looper.getMainLooper());
    boolean pressed,blockTap,stoppedReplay;
    volatile boolean qualified;
    final Runnable qualify=this::qualifyHold;
    void qualifyHold(){if(pressed && active)qualified=true;}
    long since,ignoreUntil;
    volatile int preview,revision;
    volatile boolean active,released;
    volatile int result;
    private String failure="";
    Handoff.Issue issue;
    void failed(String why){
        issue=Destination.OWN_ID.equals(why)?null:new Handoff.Issue(preview,why,ui.online,ui.groups.selected);
        failure=issue==null
            ?(ui.compactRadio?why:"Still on "+Destination.target(ui.groups.selected)+"\n"+why)
            :issue.message;
        result=-1;ui.message(failure);
    }
    Dial(Main owner){ui=owner;}
    final Runnable hold=this::begin;
    final Runnable finish=this::release;
    final Runnable timeout=this::timedOut;
    void timedOut(){if(active&&!released){abort();ui.message("Selection timed out");ui.rx.resume();}}
    void cancelGesture(){
        // Do not interrupt an already committed handoff or direct selection.
        if(since==0)return;
        abort();ui.update();ui.rx.resume();
    }
    boolean deciding(){return since!=0&&!qualified;}
    void event(boolean down){
        long t=SystemClock.elapsedRealtime();
        if(arrows||ui.switching||!ui.controls.allowed(true)||ui.held||t<ignoreUntil){
            if(!down)cancelGesture();
            return;
        }
        if(down){
            if(pressed||released&&active)return;
            h.removeCallbacks(finish);pressed=true;
            if(since!=0){
                if(!active)h.postDelayed(hold,45);
                if(!qualified)h.postDelayed(qualify,250);
                return;
            }
            since=t;qualified=false;
            stoppedReplay=ui.rx.replaying;
            blockTap=ui.rx.playing!=null;
            if(blockTap)ui.rx.skip();
            h.postDelayed(hold,60);
            h.postDelayed(qualify,250);
        }else if(pressed){
            pressed=false;
            h.removeCallbacks(hold);h.removeCallbacks(qualify);
            h.postDelayed(finish,qualified?80:155);
        }
    }
    void release(){
        if(pressed||since==0)return;
        if(!ui.controls.allowed(true)||ui.held||ui.switching){cancelGesture();return;}
        h.removeCallbacks(hold);h.removeCallbacks(timeout);
        since=0;ignoreUntil=SystemClock.elapsedRealtime()+330;
        if(active&&!qualified){
            active=false;ui.generation++;ui.busy=false;ui.update();
            if(blockTap)ui.message(stoppedReplay?"Replay stopped":ui.compactRadio?"Call skipped":"Skipped • next call will play");
            else ui.message(ui.currentName());
        }
        if(!active){
            // A caller who arrived during the tap wins over replay.
            ui.rx.resume();
            if(!blockTap&&!ui.busy){
                if(ui.online)ui.rx.replay();
                else if(ui.diagnostic&&!ui.busy&&ui.clips!=null)ui.select((ui.mode+1)%ui.labels.length);
            }
            return;
        }
        commit();
    }
    Handoff.Phase phase(){return Handoff.phase(ui.switching,active,released,result);}
    private synchronized boolean freeze(){
        if(released)return false;
        released=true;
        return true;
    }
    private synchronized boolean step(int g,int direction){
        if(g!=ui.generation||!active||released)return false;
        preview=ui.groups.step(preview,direction);
        revision++;
        return true;
    }
    void commit(){
        if(!freeze())return;
        if(preview==ui.groups.selected){result=1;return;}
        if(ui.online&&ui.master!=null&&!Destination.reconnect(ui.groups.selected,preview)
            &&Destination.self(preview,ui.master.id)){
            failed(Destination.OWN_ID);return;
        }
        if(ui.master!=null){ui.echo.reset();ui.notice();}
        if(ui.master==null){
            ui.groups.select(preview);result=1;ui.notice();ui.update();
        }else if(ui.online&&(Destination.reconnect(ui.groups.selected,preview))){
            ui.changeNetwork(preview);
        }else if(ui.online && ui.master.tune(preview)){
            ui.switching=true;ui.notice();
            ui.rx.clear();
            ui.message("Joining "+ui.groups.title(preview));
        }else failed("Could not switch");
    }
    void abort(){
        arrows=false;
        h.removeCallbacksAndMessages(null);since=0;pressed=false;
        if(active){active=false;ui.generation++;ui.busy=false;}
        qualified=false;released=true;
    }
    void begin(){
        if(!ui.controls.allowed(true)){cancelGesture();return;}
        if(!pressed||active)return;
        if(ui.switching||ui.held||ui.master!=null&&!ui.online){cancelGesture();return;}
        start(ui.groups.selected,false);
    }
    static final int ARROW_DELAY=320;
    boolean arrows;
    private final Runnable settle=this::settleArrows;
    boolean canArrow(){
        return ui.ready&&!ui.held&&!ui.echo.session()&&!ui.diagnostic&&!ui.switching
            &&(ui.master==null||ui.online)&&!pressed&&since==0
            &&(!active||arrows||(released&&result!=0));
    }
    void arrow(int direction){
        if(!canArrow()||!ui.controls.allowed(false))return;
        if(!arrows){
            // Invalidate the old voice worker before taking ownership of the preview.
            if(active)abort();
            prepare(ui.groups.selected,true);
            arrows=true;
        }
        preview=ui.groups.step(preview,direction);
        h.removeCallbacks(settle);
        h.postDelayed(settle,ARROW_DELAY);
        ui.message(ui.compactRadio?"Preview":"Preview · "+ui.groups.title(preview));
    }
    void cancelArrows(){
        if(!arrows)return;
        abort();
        ui.message(ui.online?ui.listeningStatus():ui.currentName());
        ui.rx.resume();
    }
    private void settleArrows(){
        if(!arrows)return;
        if(!canArrow()||!ui.controls.allowed(false)||preview==ui.groups.selected){
            cancelArrows();return;
        }
        arrows=false;
        launch(true);
    }
    void choose(int direction){
        if(ui.echo.session()||ui.diagnostic)return;
        if(!ui.ready||ui.held||ui.switching||active||ui.master!=null&&!ui.online)return;
        start(ui.groups.step(ui.groups.selected,direction),true);
    }
    void start(int n,boolean direct){
        prepare(n,direct);
        launch(direct);
    }
    private void prepare(int n,boolean direct){
        if(direct&&since!=0){
            h.removeCallbacksAndMessages(null);pressed=false;since=0;
        }
        if(ui.rx.playing!=null)ui.rx.skip();
        if(ui.busy)ui.cancel();
        active=true;qualified=direct;released=false;revision=0;result=0;failure="";issue=null;ui.compass.dismissBearing();preview=n;
        ui.busy=true;ui.generation++;
    }
    private void launch(boolean direct){
        int g=ui.generation;
        ui.update();
        if(direct)commit();else h.postDelayed(timeout,30000);
        if(ui.journal.companion()){
            active=false;ui.busy=false;ui.update();return;
        }
        boolean announce=voice==ALWAYS||(voice==MOTOROLA&&!ui.phone);
        // Direct selections already committed. Only orange needs the SCO volume link.
        if(direct&&!announce){finishBrowse(result==1);return;}
        ui.worker.execute(()->browse(g,announce));
    }
    void browse(int g,boolean announce){
        boolean ok=false;
        try(Audio audio=new Audio(ui,()->g==ui.generation)){
            AudioManager am=audio.am;
            audio.open(true);
            while(!qualified){audio.check();Thread.sleep(8);}
            audio.check();
            try(RockerVolume volume=released||audio.phone||audio.headset?null:new RockerVolume(new RockerVolume.Port(){
                public int level(){return am.getStreamVolume(SCO);}
                public int maximum(){return am.getStreamMaxVolume(SCO);}
                public boolean connected(){return am.isBluetoothScoOn()&&am.getMode()==AudioManager.MODE_NORMAL;}
                public void set(int value){am.setStreamVolume(SCO,value,0);}
                public void pause()throws Exception{audio.check();Thread.sleep(10);}
            })){
                if(volume!=null)volume.center();
                int spoken=-1;
                long wait=0;
                while(true){
                    audio.check();
                    if(!released&&volume!=null){
                        int direction=volume.direction();
                        if(direction!=0){
                            if(!step(g,direction))continue;
                            volume.center();
                        }
                    }
                    if(spoken!=revision){
                        spoken=revision;
                        int n=preview;
                        final int version=spoken;
                        ui.post(g,()->{
                            if(phase()==Handoff.Phase.PREVIEW&&revision==version)
                                ui.message(ui.groups.title(n));
                        });
                        audio.interrupt=()->!released && (version!=revision || volume!=null&&volume.changed());
                        if(announce)audio.play(ui.groups.read(n),16000,audio.speaker);
                        audio.interrupt=null;
                    }
                    if(released){
                        // Give volume back before waiting on a network handoff.
                        if(volume!=null)volume.close();
                        if(result!=0)break;
                        if(wait==0)wait=SystemClock.elapsedRealtime();
                        if(SystemClock.elapsedRealtime()-wait>51000)break;
                    }
                    Thread.sleep(20);
                }
                ok=result==1;
                if(ok){
                    short[] tone=new short[1680];
                    for(int i=0;i<tone.length;i++)tone[i]=(short)(2400*Math.sin(Math.PI*i/tone.length)*Math.sin(2*Math.PI*(i<840?760:1050)*i/16000));
                    audio.play(tone,16000,audio.speaker);
                }else audio.play(announce?ui.groups.read(0):FavoriteSpeech.cue(true),16000,audio.speaker);
            }
        }catch(RockerVolume.Unavailable unavailable){
            ui.post(g,()->{
                if(!released){
                    abort();ui.message("Volume not responding • use Favorites");ui.rx.resume();
                }else finishBrowse(false);
            });
            return;
        }catch(Exception e){if(g==ui.generation)Log.w("RelayVoice","Favorites audio failed");}
        final boolean success=ok;
        ui.post(g,()->finishBrowse(success));
    }
    void finishBrowse(boolean success){
        active=false;ui.busy=false;h.removeCallbacks(timeout);
        if(!success&&pressed){pressed=false;since=0;h.removeCallbacks(qualify);}
        if(result==1)ui.message(ui.online?ui.listeningStatus():"Selected • "+ui.currentName());
        else if(!failure.isEmpty())ui.message(failure);
        else if(ui.switching)ui.message("Joining "+ui.groups.title(preview));
        else ui.message("Switch failed • "+ui.currentName());
        ui.rx.resume();
    }
}
