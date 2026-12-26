package local.relay.voice;

import android.media.AudioManager;
import android.media.AudioDeviceInfo;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
import android.os.SystemClock;
import java.io.IOException;
import java.util.List;

/** A recorder can stay routed and running while Android silences its input. */
final class MicPolicy extends AudioManager.AudioRecordingCallback implements AutoCloseable {
    private final AudioRecord recorder;
    private volatile boolean silenced;
    private volatile AudioDeviceInfo expected;
    private volatile boolean routeLost;
    private boolean subscribed;
    private long nextRead;

    private final VoiceHeadset lease;
    MicPolicy(AudioRecord recorder){this(recorder,null);}
    private final AudioDeviceInfo speaker;
    MicPolicy(AudioRecord recorder,VoiceHeadset lease){this(recorder,lease,null);}
    private final String handset;
    MicPolicy(AudioRecord recorder,VoiceHeadset lease,AudioDeviceInfo speaker){
        this(recorder,lease,speaker,null);
    }
    MicPolicy(AudioRecord recorder,VoiceHeadset lease,AudioDeviceInfo speaker,String handset){
        this.handset=handset;
        this.speaker=speaker;
        this.lease=lease;
        this.recorder=recorder;
        try{
            recorder.registerAudioRecordingCallback(Runnable::run,this);
            subscribed=true;
        }catch(RuntimeException unavailable){
            // Some audio services reject callbacks. Use snapshots while held.
        }
    }
    // Arm after the selected input settles. A call can briefly reroute even
    // the built-in mic between two bursts. Keep that change latched until
    // this recorder is discarded, even if Android restores the original port.
    void lockInput(AudioDeviceInfo input){expected=input;}
    void confirmInput(AudioDeviceInfo input)throws IOException{
        lockInput(input);
        check(true);
    }
    // A port number alone cannot distinguish two headsets if Android
    // reuses it. Reject conflicting identities even between audio frames.
    // A saved headset requires positive identification even if Android
    // reuses its port. Ordinary pairing still supports redacted addresses.
    // Compare the routed port against both halves of the headset. One
    // side can be redacted at discovery but identified during playback or
    // capture. A reused ID must never override a known address conflict.
    static boolean samePort(AudioDeviceInfo target,AudioDeviceInfo actual,VoiceHeadset lease,AudioDeviceInfo peer){
        if(!samePort(target,actual))return false;
        if(lease==null&&peer==null)return true;
        String address=actual.getAddress();
        if(lease!=null){
            if(!lease.savedAddress().isEmpty()&&!lease.savedAddress().equalsIgnoreCase(address))return false;
            return lease.speaker!=null&&VoiceHeadset.Endpoint.compatible(lease.speaker.address,address)&&
                (lease.mic==null||VoiceHeadset.Endpoint.compatible(lease.mic.address,address));
        }
        return VoiceHeadset.Endpoint.compatible(peer.getAddress(),address);
    }
    // Android can restore the Motorola speaker before the microphone after
    // a phone call. With no peer port, require a positive address match.
    static boolean identifiedHandset(AudioDeviceInfo device,String paired){
        return device!=null&&device.getType()==AudioDeviceInfo.TYPE_BLUETOOTH_SCO&&
            !VoiceHeadset.Endpoint.hidden(paired)&&paired.equalsIgnoreCase(device.getAddress());
    }
    // Both discovery ports may be redacted. A later route can reveal a
    // different accessory on the same port number as the paired handset.
    static boolean handsetPort(AudioDeviceInfo target,AudioDeviceInfo actual,AudioDeviceInfo peer,String paired){
        if(peer==null)return samePort(target,actual)&&identifiedHandset(target,paired)&&identifiedHandset(actual,paired);
        return samePort(target,actual,null,peer)&&actual.getType()==AudioDeviceInfo.TYPE_BLUETOOTH_SCO&&
            VoiceHeadset.Endpoint.compatible(paired,actual.getAddress());
    }
    static boolean samePort(AudioDeviceInfo target,AudioDeviceInfo actual){
        if(target==null||actual==null||target.getId()!=actual.getId()||target.getType()!=actual.getType())return false;
        int type=target.getType();
        if(type!=AudioDeviceInfo.TYPE_BLUETOOTH_SCO&&type!=AudioDeviceInfo.TYPE_BLE_HEADSET)return true;
        return VoiceHeadset.Endpoint.compatible(target.getAddress(),actual.getAddress());
    }
    private void observe(AudioRecordingConfiguration config){
        if(config.isClientSilenced())silenced=true;
        AudioDeviceInfo target=expected;
        if(target==null||routeLost)return;
        try{
            AudioDeviceInfo actual=config.getAudioDevice();
            // Some devices omit the port. Per-burst getRoutedDevice checks
            // remain mandatory, including when no callback is available.
            // A transient switch may only be visible in this callback.
            // Apply the same paired identity check as the live recorder.
            if(actual!=null){
                boolean matches=handset!=null?handsetPort(target,actual,speaker,handset):
                    samePort(target,actual,lease,speaker);
                if(!matches)routeLost=true;
            }
        }catch(RuntimeException unavailable){routeLost=true;}
    }
    // AudioRecord scopes this callback to this recorder. A later restoration
    // never authorizes resuming an interrupted press, even between two frames.
    @Override public void onRecordingConfigChanged(List<AudioRecordingConfiguration> changes){
        for(AudioRecordingConfiguration config:changes)observe(config);
    }
    boolean interrupted(){return silenced||routeLost;}

    void check(boolean force)throws IOException{
        long now=SystemClock.elapsedRealtime();
        if(!interrupted()&&(force||now>=nextRead)){
            nextRead=now+(subscribed?1000:250);
            try{
                // No active snapshot yet is possible during route startup.
                AudioRecordingConfiguration config=recorder.getActiveRecordingConfiguration();
                if(config!=null)observe(config);
            }catch(RuntimeException failure){
                throw new IOException("Unable to check microphone • release PTT and try again",failure);
            }
        }
        requireInput();
    }
    // Sample the recorder before the final route and phone ownership check.
    // A recording callback can still revoke input while that check is running.
    void verifyRoute(boolean force,MicReader.Check route)throws IOException{
        check(force);
        route.verify();
        requireInput();
    }
    void verifyBurst(int sent,MicReader.Check route)throws IOException{
        // Press asks twice for the opener, on either side of the header.
        // The callback may still be queued at both points.
        verifyRoute(sent==0,route);
    }
    private void requireInput()throws IOException{
        if(routeLost)throw new IOException("Mic route changed • release PTT and check the audio input");
        if(silenced)throw new IOException("Android silenced the mic • release PTT and check other voice apps");
    }
    @Override public void close(){
        try{recorder.unregisterAudioRecordingCallback(this);}catch(RuntimeException ignored){}
    }
}
