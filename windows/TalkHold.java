package local.relay.voice;

// A hold belongs to exactly one Session. Releases can come from BLE, Win32 or Swing.
final class TalkHold {
    enum Input { MOUSE, SPACE, GLOBAL, TID, AINA, CONTROLLER }
    record Local(long window,java.util.function.LongSupplier foreground,java.util.function.BooleanSupplier down,
                 long captureOwner,java.util.function.LongSupplier capture){
        Local(long window,java.util.function.LongSupplier foreground,java.util.function.BooleanSupplier down){
            this(window,foreground,down,0,null);
        }
        boolean focused(){return window!=0&&foreground.getAsLong()==window;}
        boolean captured(){return captureOwner==0||capture.getAsLong()==captureOwner;}
        static Local capture(Input input){
            return switch(input){
                case SPACE -> new Local(Hotkey.localWindow(),Hotkey::localWindow,Hotkey::spaceDown);
                case MOUSE -> new Local(Hotkey.localWindow(),Hotkey::localWindow,Hotkey::primaryDown,
                    Hotkey.mouseCapture(),Hotkey::mouseCapture);
                default -> null;
            };
        }
    }
    private Local local;
    record Chord(java.util.function.BooleanSupplier down,java.util.function.BooleanSupplier current){}
    private Chord global;
    private boolean lifted;
    private Input owner,released;
    private boolean interrupted;
    private long began,duration;
    synchronized void start(Input input,long now,int seconds){
        start(input,now,seconds,null);
    }
    synchronized void start(Input input,long now,int seconds,Local check){
        local=check;global=null;lifted=false;interrupted=false;owner=input;released=null;began=now;duration=seconds*1_000_000_000L;
    }
    synchronized void startGlobal(long now,int seconds,Chord chord){
        start(Input.GLOBAL,now,seconds);
        global=chord;
    }
    synchronized void release(Input input){
        if(owner!=input)return;
        if(input==Input.GLOBAL)lifted=true;
        released=input;
        owner=null;
    }
    // The key is up, but the codec may still be draining its final samples.
    synchronized void cancelTail(Input input){if(released==input)stop();}
    synchronized void cancel(Input input){if(owner==input)stop();}
    synchronized void stop(){owner=released=null;local=null;global=null;interrupted=true;}
    synchronized void leaveWindow(){
        if(local!=null||owner==Input.SPACE||owner==Input.MOUSE)stop();
    }
    synchronized boolean canDrain(){
        if(local!=null&&!local.focused())stop();
        if(global!=null&&(!global.current.getAsBoolean()||lifted&&global.down.getAsBoolean()))stop();
        return !interrupted;
    }
    synchronized boolean live(long now){
        if(!canDrain())return false;
        // Capture can observe a physical release even if the Win32 hotkey
        // loop is stalled. Foreground ownership is irrelevant for this chord.
        if(owner==Input.GLOBAL&&global!=null&&!global.down.getAsBoolean())release(Input.GLOBAL);
        if(now-began>=duration||owner!=null&&local!=null&&!local.down.getAsBoolean())owner=null;
        if(owner==Input.MOUSE&&local!=null&&!local.captured())stop();
        return owner!=null;
    }
}
