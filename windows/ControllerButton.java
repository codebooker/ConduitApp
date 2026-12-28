package local.relay.voice;

import java.io.IOException;

/** One selected controller, trained anew after each open. All times in milliseconds. */
final class ControllerButton {
    int number;
    boolean neutral,held;
    long last=-1;
    private boolean hidStarted;
    BleMask.Edge hid(int key,long now)throws IOException{
        // Raw HID sends changes only. -2 is helper liveness before the
        // first report, never an inferred release or a trained button.
        if(key==-2){
            if(hidStarted)throw new IOException("HID switch restarted · Test again");
            check(now);last=now;return BleMask.Edge.NONE;
        }
        if(!hidStarted){
            hidStarted=true;
            // The first down/up pair is exclusively for training. Java
            // cannot enable network use until the physical release arrives.
            neutral=true;
        }
        return sample(key,now);
    }
    void check(long now)throws IOException{
        if(last>=0&&(now<last||now-last>450))throw new IOException("Controller stalled · Test again");
    }
    BleMask.Edge sample(int key,long now)throws IOException{
        check(now);last=now;
        if(key< -1||key>128)throw new IOException("Invalid controller button");
        if(key==0){
            neutral=true;
            if(!held)return BleMask.Edge.NONE;
            held=false;return BleMask.Edge.RELEASE;
        }
        if(!neutral)return BleMask.Edge.NONE;
        if(key<0||number!=0&&number!=key){
            neutral=false;
            if(held){held=false;return BleMask.Edge.LOST;}
            return BleMask.Edge.NONE;
        }
        if(held)return BleMask.Edge.NONE;
        number=key;held=true;return BleMask.Edge.PRESS;
    }
}
