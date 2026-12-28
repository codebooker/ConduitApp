package local.relay.voice;

import javax.sound.sampled.*;

// Only the playback thread opens and retires lines. A PTT cue or Skip may race removal.
final class LiveOutput implements AutoCloseable {
    interface Factory { SourceDataLine get() throws LineUnavailableException; }
    private final Factory factory;
    private final Runnable invalidatePresses;
    private volatile SourceDataLine line;
    private volatile SourceDataLine failed;
    private final java.util.concurrent.atomic.AtomicLong requested=new java.util.concurrent.atomic.AtomicLong();
    private volatile long applied;
    void reopen(){requested.incrementAndGet();invalidatePresses.run();}
    boolean changing(){return applied!=requested.get();}
    long route(){return applied;}
    private long retryAt;
    volatile boolean missing;

    LiveOutput(Factory factory){this(factory,()->{});}
    LiveOutput(Factory factory,Runnable invalidatePresses){this.factory=factory;this.invalidatePresses=invalidatePresses;}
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
    private void failedLine(SourceDataLine current){
        if(current!=line||current==failed)return;
        failed=current;
        // A cue or flush runs between playback polls. Cancel a held PTT now,
        // but let ready() retire the line on the normal playback path.
        missing=true;
        invalidatePresses.run();
    }
    void flush(){
        var current=line;
        if(current!=null)try{current.flush();}catch(RuntimeException e){failedLine(current);}
    }
    void cue(byte[] sound){cue(sound,()->true);}
    void cue(byte[] sound,java.util.function.BooleanSupplier live){
        var current=line;
        if(current==null||missing||changing())return;
        boolean submitted=false,keep=false;
        try{
            if(current.available()<sound.length||!live.getAsBoolean()||changing()||current!=line)return;
            submitted=true;
            if(current.write(sound,0,sound.length)!=sound.length)failedLine(current);
            else keep=live.getAsBoolean()&&current==line&&!changing();
        }catch(RuntimeException e){failedLine(current);}
        finally{
            // The driver can accept a tone and block until after key-up or
            // replacement. Discard its queued samples on that endpoint only.
            if(submitted&&!keep)try{current.flush();}catch(RuntimeException e){failedLine(current);}
        }
    }
    private void lost(long now){
        missing=true;
        invalidatePresses.run();
        retryAt=now+1_000_000_000L;
        close();
    }
    boolean ready(long now){
        long target=requested.get();
        if(target!=applied){
            flush();close();
            retryAt=now;
        }
        if(line!=null){
            try{if(line!=failed&&line.isOpen())return true;}catch(RuntimeException ignored){}
            lost(now);
            return false;
        }
        if(now-retryAt<0)return false;
        try{
            open();
            invalidatePresses.run();
            missing=false;
            return true;
        }catch(LineUnavailableException|RuntimeException e){
            lost(now);
            return false;
        }finally{
            // Keep changing() true while the replacement line is opening.
            applied=target;
        }
    }
    boolean write(byte[] data,boolean continuing,RadioSignal signal)throws InterruptedException{
        return write(data,continuing,signal,()->true);
    }
    boolean write(byte[] data,boolean continuing,RadioSignal signal,java.util.function.BooleanSupplier current)throws InterruptedException{
        try{
            long start=System.nanoTime();
            for(int offset=0;offset<data.length;){
                int free=line.available()&~1;
                boolean empty=continuing&&offset==0&&free==line.getBufferSize();
                // Device queries can block. Recheck after every query and
                // before each remaining slice, including after a short write.
                if(changing()||!current.getAsBoolean())return false;
                if(empty)signal.underruns++;
                if(free<0||System.nanoTime()-start>=500_000_000L)break;
                if(free==0){Thread.sleep(4);continue;}
                int count=Math.min(data.length-offset,free);
                int wrote=line.write(data,offset,count);
                // The driver may accept a whole block, then block until the
                // call expires or this output is retired. Flush its own line
                // before returning, even when there is no next slice.
                if(changing()||!current.getAsBoolean()){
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
