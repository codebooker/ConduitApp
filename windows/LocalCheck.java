package local.relay.voice;

final class LocalCheck {
    final Desk desk;
    volatile boolean busy,recording;
    volatile byte[] audio;
    final TestCapture capture;
    LocalCheck(Desk desk){this.desk=desk;capture=new TestCapture(desk.ui);}
    void play(byte[] data){
        desk.ui.replayAudio.play(()->data);
    }
    void start(){
        if(busy||desk.ui.session!=null)return;
        desk.ui.replayAudio.stop();audio=null;busy=recording=true;
        var mode=desk.ui.transmitGain.current();int db=desk.ui.transmitGain.gain();
        int profile=MicCalibration.profile(desk.ui.prefs,db);
        String level=mode.title+"  ·  "+TransmitGain.labelDb(db);
        desk.ui.status("Local mic test  ·  "+level);
        capture.start(()->recording,(frame,ms)->desk.local.sample(frame,0,frame.length),
            raw->TransmitGain.preview(raw,mode,db,profile),processed->{
                busy=recording=false;desk.ui.lastAudio=null;
                int peak=0;
                for(short sample:processed)peak=Math.max(peak,Math.abs((int)sample));
                audio=Session.pcm(processed,100);
                desk.ui.status(audio.length>0?level+"  ·  Peak "+RadioSignal.display(peak):"Hold Space to record a test");
                if(audio.length>0&&!desk.muted&&desk.page==0&&desk.ui.isActive())play(audio);
            },message->{
                busy=recording=false;
                desk.ui.status(message);
            });
    }
}
