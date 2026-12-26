package local.relay.voice;

import java.util.function.BooleanSupplier;

final class PlaybackButton extends GuardedButton {
    PlaybackButton(Main owner){super(owner);}
    @Override BooleanSupplier snapshot(){
        int generation=owner.generation;
        Master session=owner.master;
        boolean stop=owner.canEndPtt();
        Incoming.Call playing=owner.rx.playing;
        Incoming.Call saved=playing==null?owner.rx.last:null;
        boolean replaying=owner.rx.replaying;
        return ()->generation==owner.generation&&session==owner.master&&stop==owner.canEndPtt()
            &&(stop||playing==owner.rx.playing&&replaying==owner.rx.replaying&&(playing!=null||saved==owner.rx.last));
    }
}
