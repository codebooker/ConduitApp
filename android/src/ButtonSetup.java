package local.relay.voice;

import android.content.SharedPreferences;
import android.view.KeyEvent;
import java.util.Locale;

/** All edits happen in the settings window so captured keys cannot run an action. */
final class ButtonSetup {
    final SettingsPage page;
    final Controls controls;
    final SharedPreferences prefs;
    final KeyCapture capture=new KeyCapture();
    int selected;
    boolean listening;
    final Runnable timeout=()->expired();
    ButtonSetup(SettingsPage page){
        this.page=page;controls=page.m.controls;prefs=controls.prefs;
    }
    boolean sonim(){
        return android.os.Build.MANUFACTURER.toLowerCase(Locale.ROOT).contains("sonim")||controls.sideSeen();
    }
    String mapped(int i){
        String name=KeyCapture.display(controls.savedText("name"+i,""));
        if(prefs.contains("key"+i)&&(controls.savedText("key"+i,"").isEmpty()||controls.binding(i)==null))
            name="Assign again";
        if(sonim()&&Controls.sideAction(prefs)==i)name=name.isEmpty()?"SIDE":"SIDE + "+name;
        return name.isEmpty()?"Unassigned":name;
    }
    void list(){
        page.section("Actions");
        for(int i=0;i<controls.actions.length;i++){
            int index=i;
            page.row(controls.actions[i],mapped(i),()->{selected=index;page.open(SettingsPage.ASSIGN);});
        }
        page.section("Setup");
        if(sonim())page.row("Sonim programmable keys","Open Android settings",()->{
            try{page.m.startActivity(new android.content.Intent().setClassName("com.android.settings","com.android.settings.Settings$ProgrammableKeyActivity"));}
            catch(Exception ex){page.j.toast("Open Android Settings → Programmable keys");}
        });
        page.row("Reset assignments","Review before clearing",()->page.open(SettingsPage.RESET_KEYS));
        page.note("Android must send the key to Conduit. Close other PTT apps first. Some scanner keys are reserved.");
    }
    void clear(){
        page.body.removeCallbacks(timeout);listening=false;capture.clear();
    }
    void expired(){
        if(!listening)return;
        clear();page.render();page.j.toast("No key saved. Try again.");
    }
    void begin(){
        clear();listening=true;page.body.postDelayed(timeout,15000);page.render();page.scroll.scrollTo(0,0);
    }
    boolean event(String id,String name,boolean down,boolean canceled,int repeat){
        return event(id,name,down,canceled,repeat,-1,"");
    }
    private boolean event(String id,String name,boolean down,boolean canceled,int repeat,int device,String descriptor){
        if(!listening||page.page!=SettingsPage.ASSIGN||!page.isShowing())return false;
        if(page.m.tabs.top()!=page||!page.surface.hasWindowFocus())return true;
        capture.event(id,name,down,canceled,repeat,device,descriptor);
        if(capture.reviewing){listening=false;page.body.removeCallbacks(timeout);}
        if(repeat==0)page.render();
        return true;
    }
    boolean key(KeyEvent e){
        if(!listening||!Controls.assignable(e))return false;
        int k=e.getKeyCode(),scan=e.getScanCode();
        boolean side=Controls.sonimSwitch(k,scan);
        String descriptor=side?"":Controls.descriptor(e);
        if(!side&&descriptor.isEmpty()){
            clear();page.render();page.j.toast("Android couldn’t identify that button. Try another key.");
            return true;
        }
        return event(side?"side":"key:"+k+":"+scan,side?"SIDE":KeyCapture.display(KeyEvent.keyCodeToString(k).replace("KEYCODE_","")+" / "+scan),
            e.getAction()==KeyEvent.ACTION_DOWN,e.isCanceled(),e.getRepeatCount(),side?-1:e.getDeviceId(),descriptor);
    }
    void done(SharedPreferences.Editor edit){
        edit.apply();page.m.update();page.open(SettingsPage.BUTTONS);
    }
    void assign(){
        page.section(controls.actions[selected]);
        if(listening){
            page.note(capture.id.isEmpty()?"Press and release one device key within 15 seconds.":"Release "+capture.label);
            page.section("Waiting for a key");
            page.row("Cancel","Keep existing assignments",()->{clear();page.render();});
            return;
        }
        if(capture.reviewing){
            boolean side=capture.id.equals("side");
            int old=side?Controls.sideAction(prefs):-1;
            if(!side)for(int i=0;i<controls.actions.length;i++)
                if(capture.id.equals(controls.savedText("key"+i,"")))old=i;
            if(old>=0&&old!=selected)page.note("This moves "+capture.label+" from "+controls.actions[old]+".");
            if(!side&&prefs.contains("key"+selected)&&old!=selected)
                page.note("Replaces "+KeyCapture.display(controls.savedText("name"+selected,"the current key"))+".");
            page.section("Review assignment");
            if(!side)page.note("This key will work on the input device Android identified. If pairing changes, assign it again.");
            page.row("Assign "+capture.label,controls.actions[selected],()->{
                if(!capture.reviewing||!page.m.phone)return;
                SharedPreferences.Editor edit=prefs.edit();
                if(side)edit.putInt("side",selected).putBoolean("sideSeen",true);
                else{
                    for(int i=0;i<controls.actions.length;i++)if(capture.id.equals(controls.savedText("key"+i,"")))
                        edit.remove("key"+i).remove("name"+i).remove("device"+i);
                    edit.putString("key"+selected,capture.id).putString("name"+selected,capture.label).putString("device"+selected,capture.binding);
                }
                done(edit);
            });
            page.row("Try another key","",this::begin);
            page.row("Cancel","Keep current assignments",()->page.open(SettingsPage.BUTTONS));
            return;
        }
        page.row("Choose a key",mapped(selected),this::begin);
        if(prefs.contains("key"+selected))
            page.row("Remove "+KeyCapture.display(controls.savedText("name"+selected,"key")),"Remove this key only",()->
                done(prefs.edit().remove("key"+selected).remove("name"+selected).remove("device"+selected)));
        if(sonim()&&Controls.sideAction(prefs)==selected)
            page.row("Unassign SIDE","Leave SIDE inactive in Conduit",()->done(prefs.edit().putInt("side",-1)));
        page.note("Choose a key, then press and release it. Review the assignment before saving.");
    }
    void reset(){
        page.note("This removes your custom key assignments in Conduit."+(sonim()?" SIDE returns to push to talk.":"")+" Android settings stay unchanged.");
        page.section("Confirm reset");
        page.row("Keep assignments","",()->page.open(SettingsPage.BUTTONS));
        page.row("Reset assignments","",()->{
            SharedPreferences.Editor edit=prefs.edit().remove("side").remove("sideSeen");
            for(int i=0;i<controls.actions.length;i++)edit.remove("key"+i).remove("name"+i).remove("device"+i);
            done(edit);
        });
    }
}
