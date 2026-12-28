package local.relay.voice;

import javax.sound.sampled.*;

// Only the playback thread opens and retires lines. A PTT cue or Skip may race removal.
final class LiveOutput implements AutoCloseable {
    interface Factory { SourceDataLine get() throws LineUnavailableException; }
    private final Factory factory;
    private volatile SourceDataLine line;
    private volatile SourceDataLine failed;
    private int failures;
    volatile long generation;
    private long retryAt;
    volatile boolean missing;

    private final Runnable onFailure;
    LiveOutput(Factory factory){this(factory,()->{});}
    LiveOutput(Factory factory,Runnable onFailure){this.factory=factory;this.onFailure=onFailure;}
    private void failedLine(SourceDataLine current){
        if(current!=line||failed==current)return;
        failed=current;
        missing=true;
        generation++;
        onFailure.run();
    }
    void openForSession(boolean retryMissingOutput,long now)throws LineUnavailableException{
        try{open();}
        catch(LineUnavailableException|RuntimeException unavailable){
            if(!retryMissingOutput)throw unavailable;
            lost(now);
        }
    }
    void open() throws LineUnavailableException {
        var next=factory.get();
        try{
            next.open(Session.OUT,4800);
            next.start();
            failed=null;
            line=next;
        }finally{
            if(line!=next)closeLine(next);
        }
    }
    private static void closeLine(SourceDataLine old){
        if(old!=null)try{old.close();}catch(RuntimeException ignored){}
    }
    public void close(){
        var old=line;
        line=null;
        closeLine(old);
    }
    void flush(){
        var current=line;
        if(current!=null)try{current.flush();}catch(RuntimeException e){failedLine(current);}
    }
    void cue(byte[] sound){cue(sound,()->true);}
    void cue(byte[] sound,java.util.function.BooleanSupplier live){
        var current=line;
        if(current==null||missing)return;
        boolean submitted=false,keep=false;
        try{
            if(current.available()<sound.length||!live.getAsBoolean()||missing||current!=line)return;
            submitted=true;
            if(current.write(sound,0,sound.length)!=sound.length)failedLine(current);
            else keep=live.getAsBoolean()&&!missing&&current==line;
        }catch(RuntimeException e){failedLine(current);}
        finally{
            // A blocked write can finish after key-up or speaker removal.
            // Only discard the buffer that received this cue.
            if(submitted&&!keep)try{current.flush();}catch(RuntimeException e){failedLine(current);}
        }
    }
    private void lost(long now){
        if(!missing){missing=true;generation++;}
        // Quick Bluetooth recovery, then back off while the device is away.
        failures=Math.min(4,failures+1);
        retryAt=now+(1L<<(failures-1))*1_000_000_000L;
        close();
    }
    boolean ready(long now){
        if(line!=null){
            try{if(line!=failed&&line.isOpen())return true;}catch(RuntimeException ignored){}
            lost(now);
            return false;
        }
        if(now-retryAt<0)return false;
        try{
            open();
            failures=0;missing=false;
            return true;
        }catch(LineUnavailableException|RuntimeException e){
            lost(now);
            return false;
        }
    }
    boolean write(byte[] data,boolean continuing,RadioSignal signal,java.util.function.BooleanSupplier current)throws InterruptedException{
        if(missing)return false;
        try{
            long start=System.nanoTime();
            for(int offset=0;offset<data.length;){
                int free=line.available()&~1;
                boolean empty=continuing&&offset==0&&free==line.getBufferSize();
                // Device queries can block. Recheck after every query and
                // before each remaining slice, including after a short write.
                if(!current.getAsBoolean())return false;
                if(empty)signal.underruns++;
                if(free<0||System.nanoTime()-start>=500_000_000L)break;
                if(free==0){Thread.sleep(4);continue;}
                int count=Math.min(data.length-offset,free);
                int wrote=line.write(data,offset,count);
                // A driver can accept the last slice and block until the
                // caller expires. Flush only this worker's own endpoint.
                if(!current.getAsBoolean()){
                    flush();
                    return false;
                }
                if(wrote<=0||wrote>count||(wrote&1)!=0)break;
                offset+=wrote;
                if(offset==data.length)return true;
            }
        }catch(RuntimeException ignored){}
        lost(System.nanoTime());
        return false;
    }
}
