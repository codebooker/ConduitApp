package local.relay.voice;
import android.content.SharedPreferences;
import android.view.KeyEvent;
import android.hardware.input.InputManager;

final class Controls {
    final Main ui;
    final SharedPreferences prefs;
    static final String[] actions={"Push to talk","Skip or replay","Previous favorite","Next favorite","Mute / unmute","Stop transmission"};
    String owner="";

    Controls(Main m){
        ui=m;prefs=m.getSharedPreferences("buttons",0);
        presence=new MappedDevice.Auto(()->ui.getSystemService(InputManager.class),ui::update);
        if("RS60".equalsIgnoreCase(android.os.Build.MODEL)){
            for(int i=0;i<actions.length;i++)if("key:292:250".equals(savedText("key"+i,"")))
                prefs.edit().remove("key"+i).remove("name"+i).remove("device"+i).putInt("side",i).apply();
        }
    }
    static final String[] displayModes={"Auto","Always show","Hide"};
    int displayMode(){return displayMode(ui.getSharedPreferences("display",0));}
    static int displayMode(SharedPreferences display){
        try{
            int value=display.getInt("ptt",0);
            return value>=0&&value<displayModes.length?value:0;
        }catch(ClassCastException invalid){return 0;}
    }
    static int sideAction(SharedPreferences buttons){
        try{
            int value=buttons.getInt("side",0);
            return value>=0&&value<actions.length?value:-1;
        }catch(ClassCastException invalid){return -1;}
    }
    boolean sideSeen(){
        try{return prefs.getBoolean("sideSeen",false);}
        catch(ClassCastException invalid){return false;}
    }
    String savedText(String key,String fallback){
        try{return prefs.getString(key,fallback);}
        catch(ClassCastException invalid){return fallback;}
    }
    // Empty denotes a legacy mapping with no device restriction. Never
    // treat an unreadable device identity as that broader permission.
    String binding(int slot){
        try{return prefs.getString("device"+slot,"");}
        catch(ClassCastException invalid){return null;}
    }
    private final MappedDevice.Auto presence;
    void stopWatching(){presence.stop();}
    boolean showTalk(boolean eligible){
        if(!eligible){stopWatching();return false;}
        boolean touching="screen".equals(owner);
        int mode=displayMode();
        boolean ble=ui.ble.available();
        boolean side=sideAction(prefs)==0&&sideSeen();
        if(mode==0&&ui.phone&&!ble&&!side){
            String binding=savedText("key0","").isEmpty()?null:binding(0);
            return presence.show(ui.visible,binding,touching);
        }
        stopWatching();
        if(touching||mode==1)return true;
        return mode==0&&!ble&&!ui.phone&&!ui.ready;
    }
    final ControlAccess.Switch handset=new ControlAccess.Switch(),orange=new ControlAccess.Switch();
    boolean menu(){
        Journal j=ui.journal;
        return ui.licenseSetup||ui.guide!=null||ui.isFinishing()||ui.isDestroyed()||ui.form!=null||ui.panel!=null||
            ui.scanner!=null||ui.wrlScan!=null||j==null||j.page!=null||j.library!=null||j.pendingFile!=null;
    }
    boolean allowed(boolean background){
        return !ui.calls.blocked()&&ControlAccess.allowed(ui.ready&&ui.foreground,ui.visible,ui.hasWindowFocus(),menu(),background);
    }
    boolean radio(){return radio("");}
    private boolean radio(String source){
        return allowed(ControlAccess.backgroundRadio(ui.master!=null,ui.echo.session(),source));
    }
    private MappedDevice mapped;
    private void forgetMapped(){
        if(mapped!=null)mapped.close();
        mapped=null;
    }
    private void mappedDown(String key,int device,long downTime,String binding){
        if(!owner.isEmpty()||!radio())return;
        if(device>=0){
            mapped=new MappedDevice(()->ui.getSystemService(InputManager.class),
                binding,device,()->{
                    if(!owner.equals(key)){forgetMapped();return;}
                    ui.echo.keyReleased(1);
                    cancelKey(key);
                    hold(key,false);
                });
            if(!mapped.start()){
                forgetMapped();ui.message("Device key unavailable");return;
            }
        }
        hold(key,true,downTime);
        if(!owner.equals(key))forgetMapped();
    }
    void reset(){
        forgetMapped();
        owner="";sideHeld=false;handset.clear();orange.clear();ui.echo.down=false;
    }
    void handsetRestart(){
        // The same socket has repeated its greeting. Abort its current gesture,
        // but keep each physical switch latched until an actual key-up.
        if("motorola".equals(owner)){
            if(ui.echo.active||owner.equals(ui.source))ui.cancel();
            hold("motorola",false);
        }
        ui.dial.cancelGesture();
    }
    void motorola(boolean down){
        // Handset suppresses duplicate releases and can discard a stale
        // down before dispatch. Its up still warrants a call-state check.
        ControlAccess.Edge edge=handset.change(down,radio("motorola"));
        if(!down)checkUnownedRelease("motorola");
        if(edge!=ControlAccess.Edge.IGNORE)hold("motorola",edge==ControlAccess.Edge.PRESS);
    }
    void orange(boolean down){
        // A running call can always be stopped, regardless of the current view.
        boolean stop=down&&ui.echo.active;
        ControlAccess.Edge edge=orange.change(down,allowed(!ui.echo.session()));
        if(stop){
            if(ui.echo.session())ui.echo.cancelTest();
            else ui.cancel();
            return;
        }
        if(edge==ControlAccess.Edge.CANCEL){ui.dial.cancelGesture();return;}
        if(edge==ControlAccess.Edge.IGNORE)return;
        if(ui.echo.session()){
            if(down&&ui.rx.playing!=null)ui.rx.skipCurrent();
            return;
        }
        if(!ui.diagnostic)ui.dial.event(down);
    }
    // Presses blocked by a phone call never acquire an owner. Their
    // release can still detect a missed hangup, without starting PTT.
    // Owned releases already check the mode in Parrot.edge(false).
    private void checkUnownedRelease(String id){
        if(!id.equals(owner))ui.calls.released();
    }
    void hold(String id,boolean down){hold(id,down,0);}
    private void hold(String id,boolean down,long downTime){
        if(down){
            if(!owner.isEmpty()||!radio(id))return;
            owner=id;ui.echo.edge(true,downTime);
            if(ui.master==null)ui.down(id);
        }else if(owner.equals(id)){
            forgetMapped();owner="";ui.echo.edge(false);ui.up(id);
        }
    }
    void screenDown(long downTime){
        // Touch shares the interruption history, never the hardware
        // permission to transmit with the activity in the background.
        if(ui.echo.freshKey(ControlAccess.KeyHistory.SCREEN,downTime)&&ui.visible&&ui.hasWindowFocus())
            hold("screen",true,downTime);
    }
    void returnedHome(){
        // Leaving a menu retires timestamped SIDE events too. A lock/unlock
        // only changes window focus and must leave background SIDE available.
        ui.echo.retireMenuKeys();
    }
    void windowBoundary(){
        // Window-owned gestures must start after Home becomes interactive.
        // Slot zero belongs to SIDE, which also works through the service.
        for(int slot=1;slot<=ControlAccess.KeyHistory.SCREEN;slot++)ui.echo.keyReleased(slot);
    }
    void blur(){
        windowBoundary();
        if("side".equals(owner)&&ui.master!=null&&ui.echo.active)return;
        if(owner.isEmpty()||owner.equals("motorola")||owner.equals("ble"))return;
        String id=owner;
        if("screen".equals(id)||mapped!=null)cancelKey(id);
        hold(id,false);
    }
    void releaseScreen(boolean canceled){
        ui.echo.keyReleased(ControlAccess.KeyHistory.SCREEN);
        if(canceled)cancelKey("screen");
        hold("screen",false);
    }
    private void cancelKey(String id){
        if(!id.equals(owner))return;
        ui.echo.cancelKey(id);
        if(id.equals(ui.source))ui.cancel();
    }
    boolean sideHeld;
    void sideKey(KeyEvent e){
        // Some firmware copies the repeat count onto the terminal event.
        // Repeats must never start a hold, but must not swallow its release.
        int action=e.getAction();
        if(action==KeyEvent.ACTION_UP||action==KeyEvent.ACTION_DOWN&&e.isCanceled())side(false,e);
        else if(action==KeyEvent.ACTION_DOWN){
            // A local down can share the release timestamp or be a repeat.
            // Even when rejected, a later Sonim copy has no timestamp.
            if(!ui.ready&&Side.current.get()==ui&&Pocket.latchRestoringSide())return;
            if(ui.echo.sideDown(e.getDownTime(),e.getRepeatCount()))side(true);
        }
    }
    void side(boolean down){side(down,null);}
    private void side(boolean down,KeyEvent release){
        boolean canceled=release!=null&&release.isCanceled();
        // onCreate publishes the new screen before onResume takes the
        // session back from Pocket. The service can still own this hold.
        if(!ui.ready&&Side.current.get()==ui){
            if(!down)Pocket.side(false,release);
            else if(Pocket.latchRestoringSide())return;
        }
        if(!ui.phone||down&&!ui.echo.allowSideCopy())return;
        if(!down){
            boolean rejected=!ui.echo.allowSideCopy();
            if(!ui.echo.releaseSide(release,sideHeld))return;
            // A rejected MCX press has no local latch. Only the release
            // that clears its copy fence can recheck a missed hangup.
            if(!sideHeld&&rejected&&ui.echo.allowSideCopy())checkUnownedRelease("side");
            if(canceled)cancelKey("side");
        }
        if(sideHeld==down)return;
        sideHeld=down;
        if(!down)checkUnownedRelease("side");
        SettingsPage page=ui.journal.page;
        if(page!=null&&page.isShowing()){
            page.buttons.event("side","SIDE",down,canceled,0);
            if(!down)hold("side",false);
            return;
        }
        if(!down){hold("side",false);return;}
        if(!radio("side"))return;
        if(!sideSeen()){
            prefs.edit().putBoolean("sideSeen",true).apply();
            ui.update();
        }
        int action=sideAction(prefs);
        if(action>=0&&action<actions.length)run(action,"side");
    }
    void run(int i,String id){
        if(!ui.phone||!radio(i==0?id:""))return;
        if(i==0)hold(id,true);
        else if(i==5){if(ui.echo.active)ui.cancel();}
        else if(!ui.held&&!ui.dial.active&&!ui.echo.session()){
            if(i==1&&ui.online)ui.ptt.performClick();
            if(i==2||i==3)ui.dial.choose(i==2?-1:1);
            if(i==4&&ui.online)ui.mute.performClick();
        }
    }
    static String descriptor(KeyEvent e){
        android.view.InputDevice input=e.getDevice();
        return input==null||input.getDescriptor()==null?"":input.getDescriptor();
    }
    static boolean assignable(KeyEvent e){
        int k=e.getKeyCode(),scan=e.getScanCode();
        return !(k==KeyEvent.KEYCODE_BACK||k==KeyEvent.KEYCODE_POWER||k==KeyEvent.KEYCODE_HOME||k==KeyEvent.KEYCODE_APP_SWITCH||
            k==KeyEvent.KEYCODE_CALL||k==KeyEvent.KEYCODE_ENDCALL||
            (k==0&&scan==0)||e.getAction()==KeyEvent.ACTION_MULTIPLE);
    }
    static boolean sonimSwitch(int k,int scan){
        return k==292&&scan==250&&"RS60".equalsIgnoreCase(android.os.Build.MODEL);
    }
    // A local RS60 key event and its MCX broadcast can straddle a tab
    // change. Remember the press without acting on it. Always retire the
    // gesture on release, even when the tab handled the key itself.
    void tabKey(KeyEvent e){
        if(e.getAction()==KeyEvent.ACTION_UP||e.getAction()==KeyEvent.ACTION_DOWN&&e.isCanceled()){
            key(e);
        }else if(ui.phone&&sonimSwitch(e.getKeyCode(),e.getScanCode()))rememberSideDown(e);
    }
    private void rememberSideDown(KeyEvent e){
        if(e.getAction()!=KeyEvent.ACTION_DOWN)return;
        if(!ui.ready)sideKey(e);
        // MCX includes the original down time. The Sonim broadcast
        // does not, so also latch the physical switch until key-up.
        else if(ui.echo.sideDown(e.getDownTime(),e.getRepeatCount()))sideHeld=true;
    }
    boolean key(KeyEvent e){
        // A local UP may arrive before focus returns. Route terminal
        // events even while the normal shortcut path is unavailable.
        if(sonimSwitch(e.getKeyCode(),e.getScanCode())&&
            (e.getAction()==KeyEvent.ACTION_UP||e.getAction()==KeyEvent.ACTION_DOWN&&e.isCanceled())&&
            (!ui.ready||sideHeld||ui.phone)){
            sideKey(e);return true;
        }
        if(!ui.phone||!assignable(e))return false;
        boolean available=ui.visible&&ui.form==null;
        int k=e.getKeyCode(),scan=e.getScanCode();
        boolean down=e.getAction()==KeyEvent.ACTION_DOWN;
        // The RS60 delivers both MCX and a local key for the same switch.
        if(sonimSwitch(k,scan)){
            if(!available&&ui.ready){
                // A dialog can dismiss between local and broadcast delivery.
                // Leave Android's handling and background radio use intact.
                if(ui.form!=null)rememberSideDown(e);
                return false;
            }
            sideKey(e);
            return true;
        }
        String id="key:"+k+":"+scan;
        if(mapped!=null&&id.equals(owner)&&mapped.device!=e.getDeviceId())return true;
        boolean terminal=!down||e.isCanceled();
        boolean held=terminal&&id.equals(owner);
        // UP can outrun the input manager's change/removal notification.
        if(held&&(e.isCanceled()||mapped!=null&&!mapped.stillHeld()))cancelKey(id);
        if(!available&&!terminal)return false;
        for(int i=0;i<actions.length;i++)if(id.equals(savedText("key"+i,""))){
            // The active press already checked the runtime device ID above.
            // A disappearing device must still be able to end its own hold.
            String binding=held?null:binding(i);
            if(!held&&(binding==null||!binding.isEmpty()&&!KeyCapture.accepts(binding,descriptor(e))))return false;
            if(terminal){
                ui.echo.keyReleased(i+1);
                if(held)hold(id,false);
                else if(i==0)checkUnownedRelease(id);
                return held||available;
            }
            if(e.getRepeatCount()==0&&ui.echo.freshKey(i+1,e.getDownTime())){
                if(i==0)mappedDown(id,e.getDeviceId(),e.getDownTime(),binding);
                else run(i,id);
            }
            return true;
        }
        if(held){hold(id,false);return true;} // Mapping changed during a hold.
        return false;
    }
}
