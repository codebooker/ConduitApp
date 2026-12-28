package local.relay.voice;

// A hold belongs to exactly one Session. Releases can come from BLE, hotkey or Swing.
final class TalkHold {
    enum Input { MOUSE, SPACE, GLOBAL, TID }
    private Input owner,released;
    private boolean interrupted;
    private long began,duration;
    private java.util.function.LongSupplier physical;
    private long stamp;
    // Serialize the final ownership check with release and loss. The radio
    // reservation can block while the physical button changes hands.
    synchronized boolean startIfCurrent(Input input,long now,int seconds,java.util.function.BooleanSupplier current){
        return startIfCurrent(input,now,seconds,current,null,-1);
    }
    synchronized boolean startIfCurrent(Input input,long now,int seconds,java.util.function.BooleanSupplier current,
            java.util.function.LongSupplier probe,long expected){
        if(!current.getAsBoolean()||probe!=null&&(expected<0||probe.getAsLong()!=expected))return false;
        start(input,now,seconds);
        if(input==Input.MOUSE||input==Input.GLOBAL){physical=probe;stamp=expected;}
        return true;
    }
    synchronized void start(Input input,long now,int seconds){
        physical=null;released=null;interrupted=false;owner=input;began=now;duration=seconds*1_000_000_000L;
    }
    synchronized void release(Input input){if(owner==input){released=input;owner=null;physical=null;}}
    // A release allows the last partial codec packet until the same device changes state.
    synchronized void cancelTail(Input input){if(released==input)stop();}
    synchronized void cancel(Input input){if(owner==input)stop();}
    synchronized void stop(){owner=released=null;physical=null;interrupted=true;}
    synchronized boolean canDrain(){return !interrupted;}
    synchronized boolean live(long now){
        if(owner!=null&&physical!=null){
            long state=physical.getAsLong();
            if(state<0)release(owner);
            else if(state!=stamp)stop();
        }
        if(owner!=null&&now-began>=duration)release(owner);
        return owner!=null;
    }
}
