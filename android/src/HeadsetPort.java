package local.relay.voice;

import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.SystemClock;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Android 12+ Bluetooth voice routing. Accessed only on the audio worker. */
@android.annotation.TargetApi(31)
final class HeadsetPort implements VoiceHeadset.Port {
    final Audio audio;
    final AudioManager manager;
    static final String SAVED="localCallHeadset";
    AudioDeviceInfo output;
    final List<AudioDeviceInfo> sinks=new ArrayList<>();
    AudioDeviceInfo[] sources;
    HeadsetPort(Audio audio){this.audio=audio;manager=audio.am;}
    private static VoiceHeadset.Endpoint endpoint(AudioDeviceInfo device){
        if(device==null)return null;
        int type=device.getType();
        if(type!=AudioDeviceInfo.TYPE_BLUETOOTH_SCO&&type!=AudioDeviceInfo.TYPE_BLE_HEADSET)return null;
        return new VoiceHeadset.Endpoint(device.getId(),type,device.getAddress());
    }
    public VoiceHeadset.Endpoint[] outputs(){
        return outputs(manager,sinks);
    }
    private static VoiceHeadset.Endpoint[] outputs(AudioManager manager,List<AudioDeviceInfo> sinks){
        sinks.clear();
        List<VoiceHeadset.Endpoint> list=new ArrayList<>();
        for(AudioDeviceInfo d:manager.getAvailableCommunicationDevices()){
            VoiceHeadset.Endpoint e=endpoint(d);
            if(e!=null&&d.isSink()){list.add(e);sinks.add(d);}
        }
        return list.toArray(new VoiceHeadset.Endpoint[0]);
    }
    public VoiceHeadset.Endpoint[] inputs(){
        sources=manager.getDevices(AudioManager.GET_DEVICES_INPUTS);
        return Arrays.stream(sources).map(HeadsetPort::endpoint).filter(e->e!=null).toArray(VoiceHeadset.Endpoint[]::new);
    }
    public boolean request(int id){
        for(AudioDeviceInfo d:sinks)if(d.getId()==id){
            output=d;
            return manager.setCommunicationDevice(d);
        }
        return false;
    }
    static VoiceHeadset.Endpoint onlyHeadset(AudioManager manager)throws IOException{
        VoiceHeadset.Endpoint selected=VoiceHeadset.select(outputs(manager,new ArrayList<>()),"");
        if(!android.bluetooth.BluetoothAdapter.checkBluetoothAddress(selected.address))
            throw new IOException("Android did not identify this headset");
        return selected;
    }
    public VoiceHeadset.Endpoint current(){return endpoint(manager.getCommunicationDevice());}
    public Runnable observe(java.util.function.Consumer<VoiceHeadset.Endpoint> listener){
        AudioManager.OnCommunicationDeviceChangedListener callback=device->{
            VoiceHeadset.Endpoint next;
            try{next=endpoint(device);}catch(RuntimeException unavailable){next=null;}
            listener.accept(next);
        };
        manager.addOnCommunicationDeviceChangedListener(Runnable::run,callback);
        return ()->manager.removeOnCommunicationDeviceChangedListener(callback);
    }
    public void clear(){manager.clearCommunicationDevice();}
    public void check()throws IOException{audio.check();}
    public long now(){return SystemClock.elapsedRealtime();}
    public void pause()throws InterruptedException{Thread.sleep(40);}
    static void start(Audio audio,VoiceHeadset.Endpoint previous,boolean requireMic,boolean streaming)throws Exception{
        HeadsetPort port=new HeadsetPort(audio);
        VoiceHeadset lease=new VoiceHeadset(port);
        try{
            lease.open(audio.owner.getSharedPreferences("buttons",0).getString(SAVED,""),previous,requireMic,streaming);
            if(requireMic){
                for(AudioDeviceInfo d:port.sources)if(d.getId()==lease.mic.id)audio.mic=d;
                audio.require(audio.mic!=null,"No Bluetooth microphone");
            }
            audio.speaker=port.output;
            audio.lease=lease;
        }finally{if(audio.lease!=lease)lease.close();}
    }
}
