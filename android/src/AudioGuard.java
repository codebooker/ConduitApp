package local.relay.voice;

import android.media.AudioManager;
import java.io.IOException;

/** Classify phone ownership before treating a lost voice link as retryable. */
final class AudioGuard {
    // Retain the acoustic guard without holding a canceled press for its full duration.
    // Count time spent checking Android against the same deadline.
    static void settleCue(MicReader.Check check,java.util.function.LongSupplier clock,
                          MicReader.Wait wait)throws IOException,InterruptedException{
        long end=clock.getAsLong()+55;
        for(;;){
            check.verify();
            long left=end-clock.getAsLong();
            if(left<=0)return;
            wait.pause(Math.min(15,left));
        }
    }
    static boolean normal(AudioManager manager,Runnable onCall){
        // Route workers outlive the screen that started them. If Android
        // cannot confirm audio ownership, interrupt this turn before the
        // output retry can reopen SCO or the encoder can flush its tail.
        try{
            if(manager!=null&&manager.getMode()==AudioManager.MODE_NORMAL)return true;
        }catch(RuntimeException unavailable){
            // The current owner rechecks mode and handles persistent outages.
        }
        if(onCall!=null)onCall.run();
        return false;
    }
    private static void mode(AudioManager manager,CallPause calls,Runnable onCall)throws IOException{
        if(calls==null){
            if(!normal(manager,onCall))throw new IOException("Audio unavailable");
        }else if(!calls.audioFree(manager))throw new IOException(calls.reason());
    }
    // Android 10/11 headsets and Motorola use the legacy SCO broadcast.
    // The request, sticky broadcast and audio mode checks all cross processes.
    private static long remaining(long until,java.util.function.LongSupplier clock)throws IOException{
        long left=until-clock.getAsLong();
        if(left<=0)throw new IOException("Bluetooth voice timed out");
        return left;
    }
    static void connectSco(MicReader.Check check,Runnable request,
                           java.util.function.BooleanSupplier connected,Runnable enable,
                           java.util.function.LongSupplier clock,MicReader.Wait wait)
            throws IOException,InterruptedException{
        long until=clock.getAsLong()+4500;
        check.verify();
        remaining(until,clock);
        request.run();
        for(;;){
            remaining(until,clock);
            check.verify();
            remaining(until,clock);
            if(connected.getAsBoolean()){
                remaining(until,clock);
                // The response may belong to a released press or a phone call.
                check.verify();
                remaining(until,clock);
                enable.run();
                remaining(until,clock);
                return;
            }
            wait.pause(Math.min(30,remaining(until,clock)));
        }
    }
    static void check(AudioManager manager,CallPause calls,Runnable onCall,boolean sco)throws IOException{
        // The read-only SCO query can stall across a call starting. Check
        // ownership last, even on a healthy link, without polling mode twice.
        boolean connected=true;
        if(sco&&manager!=null){
            try{connected=manager.isBluetoothScoOn();}
            catch(RuntimeException failure){
                mode(manager,calls,onCall);
                throw failure;
            }
        }
        mode(manager,calls,onCall);
        if(!connected)throw new IOException("Bluetooth voice link lost");
    }
}
