package local.relay.voice;

import android.hardware.input.InputManager;
import android.view.InputDevice;
import java.util.function.Supplier;

/** Main looper only. A visible Auto control follows the saved descriptor.
 * A held key follows exactly one runtime device until release or loss. */
final class MappedDevice implements InputManager.InputDeviceListener {
    /** No device scans in meter updates. Stop observation when off screen. */
    static final class Auto {
        private MappedDevice presence;
        private final Supplier<InputManager> service;
        private final Runnable changed;
        Auto(Supplier<InputManager> service,Runnable changed){
            this.service=service;this.changed=changed;
        }
        void stop(){
            if(presence!=null)presence.close();
            presence=null;
        }
        boolean show(boolean visible,String binding,boolean touching){
            // null means unassigned. Empty is an older hardware mapping
            // without a device identity, so retain its original behavior.
            if(!visible||binding==null||binding.isEmpty())stop();
            else if(presence==null||!binding.equals(presence.binding)){
                stop();
                presence=new MappedDevice(service,binding,-1,changed);
                presence.start();
            }
            return touching||binding==null||(!binding.isEmpty()&&(presence==null||!presence.available()));
        }
    }
    private InputManager inputs;
    private final Runnable changed;
    final String binding;
    final int device;
    private boolean live,available;
    private String identity;

    MappedDevice(Supplier<InputManager> service,String binding,int device,Runnable changed){
        try{inputs=service.get();}catch(RuntimeException unavailable){inputs=null;}
        this.binding=binding;this.device=device;this.changed=changed;
    }
    boolean start(){
        if(inputs==null)return false;
        try{
            // Register before sampling so removal between DOWN and registration
            // cannot leave a hold without a matching UP.
            inputs.registerInputDeviceListener(this,null);
            live=true;
            available=present();
        }catch(RuntimeException unavailable){close();}
        return available;
    }
    boolean available(){return available;}
    void close(){
        available=false;
        if(!live)return;
        live=false;
        try{inputs.unregisterInputDeviceListener(this);}catch(RuntimeException ignored){}
    }
    private boolean matches(int id){
        InputDevice input=inputs.getInputDevice(id);
        if(input==null||!input.isEnabled())return false;
        String descriptor=input.getDescriptor();
        if(!KeyCapture.accepts(binding,descriptor))return false;
        if(device<0)return true;
        // Legacy key assignments lack a saved descriptor. Pin the one
        // seen at DOWN for this hold only, without persisting it.
        String current=descriptor==null?"":descriptor;
        if(identity==null)identity=current;
        return identity.equals(current);
    }
    boolean stillHeld(){
        if(!live||device<0)return false;
        try{return matches(device);}catch(RuntimeException unavailable){return false;}
    }
    private boolean present(){
        if(device>=0)return matches(device);
        for(int id:inputs.getInputDeviceIds())if(matches(id))return true;
        return false;
    }
    private void refresh(int id,boolean replaced){
        if(!live||device>=0&&id!=device)return;
        boolean next;
        try{next=!(device>=0&&replaced)&&present();}
        catch(RuntimeException unavailable){next=false;}
        if(available==next)return;
        available=next;
        if(device>=0)close(); // A later reconnect never revives a hold.
        changed.run();
    }
    public void onInputDeviceAdded(int id){refresh(id,true);}
    public void onInputDeviceChanged(int id){refresh(id,false);}
    public void onInputDeviceRemoved(int id){refresh(id,true);}
}
