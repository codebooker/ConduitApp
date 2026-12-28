package local.relay.voice;

import java.io.*;
import java.nio.*;
import javax.sound.sampled.*;
import javax.swing.*;

final class LocalCheck {
    final Desk desk;
    volatile boolean busy,recording;
    volatile byte[] audio;
    LocalCheck(Desk desk){this.desk=desk;}
    void play(byte[] data){desk.ui.replayAudio.play(()->data);}
    void start(){
        if(busy||desk.ui.session!=null)return;
        desk.ui.replayAudio.stop();audio=null;busy=recording=true;
        var mode=desk.ui.transmitGain.current();int db=desk.ui.transmitGain.gain();
        int profile=MicCalibration.profile(desk.ui.prefs,db);
        String level=mode.title+"  ·  "+TransmitGain.labelDb(db);
        desk.ui.status("Local mic test  ·  "+level);
        Thread.ofPlatform().daemon().start(()->{
            var bytes=new ByteArrayOutputStream();
            try(var mic=desk.ui.input()){
                mic.open(Session.IN,3200);mic.start();
                byte[] chunk=new byte[640];short[] samples=new short[320];
                while(recording&&bytes.size()<480000){
                    if(mic.read(chunk,0,chunk.length)!=chunk.length)break;
                    ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples);
                    desk.local.sample(samples,0,samples.length);bytes.writeBytes(chunk);
                }
                mic.stop();
                short[] raw=new short[bytes.size()/2];
                ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(raw);
                short[] processed;
                try(var trim=new PcmFilter.Trim(db,profile)){
                    processed=raw.length==0?raw:PcmFilter.preview(raw,mode.preview,()->true);
                }
                int peak=0;
                for(short sample:processed)peak=Math.max(peak,Math.abs((int)sample));
                String summary=level+"  ·  Peak "+RadioSignal.display(peak);
                audio=Session.pcm(processed,100);
                SwingUtilities.invokeLater(()->{
                    busy=recording=false;desk.ui.lastAudio=null;
                    desk.ui.status(audio.length>0?summary:"Hold Space to record a test");
                    if(audio.length>0&&!desk.muted&&desk.page==0&&desk.ui.isActive())play(audio);
                });
            }catch(Exception e){
                SwingUtilities.invokeLater(()->{
                    busy=recording=false;
                    desk.ui.status(e instanceof LineUnavailableException?"Mic unavailable · Check Sound":"Mic test failed · Check Sound");
                    desk.ui.state.setToolTipText(Session.message(e));
                });
            }
        });
    }
}
