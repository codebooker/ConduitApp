package local.relay.voice;
import android.bluetooth.*;
import android.os.SystemClock;
import java.util.*;
import java.io.*;
final class Handset extends Thread{
    volatile Main ui;
    private Runnable lost;
    private volatile boolean pttDown;
    private boolean orangeDown,awaitRelease;
    // A release can be waiting on the main queue while Android replaces the
    // screen. A second press can already have changed the raw mask back to down.
    static final int INTERRUPTED=4,ORANGE_STOP=8;
    // A queued orange press cancels every source, even if orange-up
    // arrived before the service took ownership. Other stops are local.
    private volatile long orangeStop;
    // A complete orange press may follow a greeting in the same RFCOMM
    // read. Fence other PTT sources before the greeting reply can block.
    private volatile boolean orangePending;
    // Orange is a global stop, even while Android delays the shortcut callback.
    // A normal Motorola release or restart belongs only to its own button.
    synchronized PttInput guardOtherInput(PttInput source){
        // A different PTT may already be queued ahead of the orange callback.
        // Reject that gesture permanently, even if orange-up reached the reader
        // before Main saw either event. A new press can start after delivery.
        if(orangePending||orangeDown||orangeStop>delivered)return REVOKED;
        long captured=orangeStop;
        return new PttInput(){
            private boolean current(){return !stopped&&!orangePending&&captured==orangeStop;}
            public boolean getAsBoolean(){return source.getAsBoolean()&&current();}
            public boolean canFinish(){return source.canFinish()&&current();}
            public long receivedAt(){return source.receivedAt();}
            public boolean hasOwnTone(){return source.hasOwnTone();}
        };
    }
    static boolean cancelsHold(int mask,String owner){
        return (mask&ORANGE_STOP)!=0 || (mask&INTERRUPTED)!=0&&
            !("side".equals(owner)||"ble".equals(owner));
    }
    private long binding,epoch,delivered;
    private volatile long stops,interruptions;
    // A queued up/down pair must never renew the previous worker's hold.
    private static final PttInput REVOKED=new PttInput(){
        public boolean getAsBoolean(){return false;}
        public boolean canFinish(){return false;}
    };
    // One deadline per accepted squeeze. The reader closes capture at
    // release even if the screen or service queue is stalled. Bound only
    // the encoder tail, never the physical hold. No timer or wake lock.
    private static final long RELEASE_TAIL_MS=1500;
    private final class Hold implements PttInput {
        final long sequence=delivered,session=interruptions;
        private final long received;
        Hold(long received){this.received=received;}
        public long receivedAt(){return received;}
        volatile long finishBefore=Long.MAX_VALUE;
        public boolean getAsBoolean(){
            return fragmentValid()&&!stopped&&pttDown&&stops==sequence&&interruptions==session;
        }
        public boolean canFinish(){
            return fragmentValid()&&!stopped&&interruptions==session&&SystemClock.elapsedRealtime()<finishBefore;
        }
    }
    private Hold deliveredHold;
    synchronized PttInput press(){
        // A raw down during handoff cannot grant access to the worker.
        return deliveredHold==null?REVOKED:deliveredHold;
    }
    private java.util.function.Consumer<Runnable> dispatch;
    private java.util.function.Consumer<String> button;
    // An interrupted press may still be in the parser or behind a
    // blocking handshake write. Use the first byte's generation. Unlike
    // epoch, this does not change on a normal up/down in the same read.
    private volatile long inputGeneration; // Reader snapshots before waiting for the parser lock.
    private long lastInterruption;
    static final String STOP_ONLY="orange-stop";
    synchronized void interruptInput(){
        // A path change or call must also revoke the worker's captured gate,
        // including its normal release tail. Keep the physical button latched
        // until up, without fabricating a release for the next owner.
        interruptions++;
        deliveredHold=null;
        epoch++;
        lastInterruption=++inputGeneration;
    }
    private int transfer(){
        binding++;
        // Fence a down still in the parser just like a queued callback.
        // Preserve accepted holds and always deliver their physical release.
        inputGeneration++;
        int result=(pttDown?1:0)|(orangeDown?2:0)|(stops!=delivered?INTERRUPTED:0);
        if(orangePending||orangeStop>delivered)result|=ORANGE_STOP;
        delivered=stops;
        return result;
    }
    synchronized void detach(Runnable lost){detach(lost,null,null);}
    synchronized int detach(Runnable lost,java.util.function.Consumer<Runnable> queue,java.util.function.Consumer<String> callback){
        dispatch=queue;button=callback;
        endHandshake();
        this.lost=lost;ui=null;
        if(stopped)lost.run();
        return transfer();
    }
    synchronized int attach(Main owner){
        ui=owner;lost=null;button=null;dispatch=null;
        return stopped?-1:transfer();
    }
    volatile long closedAt;
    private synchronized void closed(){
        Main owner=ui;
        if(owner!=null)owner.runOnUiThread(()->{
            if(ui!=owner)return;
            endHandshake();if(owner.link==this)owner.lost(issue);
        });
        else if(lost!=null)lost.run();
    }
    volatile Closeable server,socket;
    volatile boolean stopped;
    volatile HandsetIssue issue=HandsetIssue.SETUP;
    // The user can take as long as needed to switch the handset on. Only time
    // the accepted control socket, including its acknowledgement write.
    static final int HANDSHAKE_MS=15000;
    boolean checking;
    final Runnable timeout=this::expire;
    Handset(Main ui){this.ui=ui;}
    // Handler time pauses in deep sleep. Start the budget on the reader
    // before dispatching to the screen, and enforce it on both threads.
    private long initialUntil;
    void accepted(){accepted(SystemClock.elapsedRealtime());}
    private void accepted(long at){
        initialUntil=at+HANDSHAKE_MS;
        ui.runOnUiThread(this::beginHandshake);
    }
    void beginHandshake(){
        if(ui.link!=this||stopped||ui.ready||checking||acknowledged)return;
        checking=true;
        long now=SystemClock.elapsedRealtime();
        if(initialUntil<=now){expire();return;}
        ui.state.postDelayed(timeout,initialUntil-now);
        ui.message("Checking handset…");
    }
    void expire(){
        if(ui.link==this&&!stopped&&checking&&!ui.ready&&!acknowledged)ui.lost(HandsetIssue.TIMEOUT);
    }
    void endHandshake(){
        checking=false;
        ui.state.removeCallbacks(timeout);
    }
    void stopLink(){stopLink(false);}
    private void stopLink(boolean notifyOwner){
        stopped=true;
        // A loss callback can immediately stop the same link again. Claim
        // the handles once, and never hold the monitor during Bluetooth I/O.
        Closeable listener,peer;
        synchronized(this){
            clearFragment();
            listener=server;server=null;
            peer=socket;socket=null;
        }
        try{
            if(notifyOwner)closed();
        }finally{
            try{if(listener!=null)listener.close();}catch(Exception ignored){}
            try{if(peer!=null)peer.close();}catch(Exception ignored){}
        }
    }
    synchronized void event(String code){event(code,android.os.SystemClock.elapsedRealtime(),false,inputGeneration);}
    private synchronized void event(String code,long receivedAt,boolean superseded,long generation){
        boolean press="102".equals(code),release="103".equals(code);
        boolean truncated=Kodiak.TRUNCATED.equals(code);
        boolean cancel=truncated||Kodiak.CANCEL.equals(code);
        // Drop the worker gate immediately. Keep a separate reader latch so
        // a trailing validated release cannot dispatch a second up event.
        if(cancel){
            if(!pttDown)return;
            if(truncated)interruptions++;
            awaitRelease=true;
            pttDown=false;
        }
        if(release)awaitRelease=false;
        if(press&&awaitRelease)return;
        if(press||release){
            if(press==pttDown)return;
            // A new squeeze retires the previous encoder tail and end tone
            // immediately, even if both edges are still queued on Main.
            // Repeated down reports above belong to the current hold.
            if(press)interruptions++;
            pttDown=press;
            // Consume a squeeze during orange selection at the reader.
            // A delayed dispatch after orange-up cannot turn it into PTT.
            if(press&&(orangeDown||superseded||generation!=inputGeneration))return;
        }
        // Latch orange at the reader, including a down that began before
        // an interruption. A repeat cannot start a new gesture after resume.
        boolean orangePress="116".equals(code);
        if(orangePress&&orangeDown)return;
        if(orangePress||"117".equals(code))orangeDown=orangePress;
        Main owner=ui;
        if(owner==null&&dispatch==null)return;
        boolean stop=cancel||release||"100".equals(code)||orangePress;
        if("100".equals(code)||orangePress)interruptions++;
        if(stop){
            if(deliveredHold!=null)deliveredHold.finishBefore=receivedAt+RELEASE_TAIL_MS;
            deliveredHold=null;stops++;epoch++;
        }
        if(orangePress)orangeStop=stops;
        long lease=binding,period=epoch,sequence=stops;
        // If only the owner changed, orange still stops an active call
        // but must not run a shortcut on the replacement screen.
        Runnable action=()->{
            boolean stopOnly;
            synchronized(Handset.this){
                if(stopped||binding!=lease||owner!=null&&this!=owner.link)return;
                if(stop)delivered=sequence;
                // Keep the immediate PTT stop above, but never replay, skip
                // or open favorites in a different audio session. Always
                // deliver orange-up so a transferred latch can clear.
                if(orangePress&&generation<lastInterruption)return;
                if(press&&period!=epoch)return;
                // Age both shortcuts and PTT from the first byte, including
                // sleep. Orange already stopped capture on the reader thread.
                // Never filter a release or time out an accepted hold here.
                boolean expired=(press||orangePress)&&SystemClock.elapsedRealtime()-receivedAt>1000;
                if(press&&expired)return;
                stopOnly=orangePress&&(expired||generation!=inputGeneration);
                if(press)deliveredHold=new Hold(receivedAt);
            }
            // The shortcut expires, but the owner still needs the stop
            // even when a restart ACK or sleep delayed the entire tap.
            String edge=cancel?"103":stopOnly?STOP_ONLY:code;
            if(owner==null)button.accept(edge);
            else{
                if("100".equals(code))endHandshake();
                owner.event(edge);
            }
        };
        if(owner==null)dispatch.accept(action);else owner.runOnUiThread(action);
    }
    // Owned by the RFCOMM reader. The first greeting makes the handset
    // ready only after the reply is flushed. A repeat is a stop signal
    // first, even if the write blocks or the main queue is busy.
    // A timely flush can beat the main queue by several seconds.
    private volatile boolean acknowledged;
    private boolean initialExpired(){
        if(stopped)return true;
        if(initialUntil==0||SystemClock.elapsedRealtime()<initialUntil)return false;
        issue=HandsetIssue.TIMEOUT;
        stopLink();
        return true;
    }
    void process(String code,OutputStream out,android.os.Handler deadlines)throws IOException{
        if(stopped)return;
        if(!"100".equals(code)){event(code);return;}
        if(!acknowledged){
            if(initialExpired())return;
            out.write(Kodiak.ACK.getBytes("US-ASCII"));
            if(initialExpired())return;
            out.flush();
            if(initialExpired())return;
            acknowledged=true;
            if(!stopped)event(code);
            return;
        }
        event(code);
        // The initial Activity timeout has already been removed. Bind the
        // restart deadline to this socket across service ownership changes.
        java.util.concurrent.atomic.AtomicBoolean pending=new java.util.concurrent.atomic.AtomicBoolean(true);
        Runnable stalled=()->{
            if(pending.getAndSet(false)&&!stopped){
                issue=HandsetIssue.TIMEOUT;
                stopLink();
            }
        };
        long until=SystemClock.elapsedRealtime()+HANDSHAKE_MS;
        deadlines.postDelayed(stalled,HANDSHAKE_MS);
        try{
            out.write(Kodiak.ACK.getBytes("US-ASCII"));
            if(SystemClock.elapsedRealtime()>=until){stalled.run();return;}
            out.flush();
            if(SystemClock.elapsedRealtime()>=until)stalled.run();
        }finally{
            pending.set(false);deadlines.removeCallbacks(stalled);
        }
    }
    // Kodiak has no periodic PTT heartbeat. Time only an unfinished control
    // frame during a hold, never the length of the transmission itself.
    private volatile long fragmentUntil=Long.MAX_VALUE;
    private android.os.Handler fragmentQueue;
    private final Runnable fragmentTimeout=this::checkFragment;
    private boolean fragmentValid(){
        long end=fragmentUntil;
        return end==Long.MAX_VALUE||android.os.SystemClock.elapsedRealtime()<end;
    }
    private synchronized void clearFragment(){
        if(fragmentQueue!=null)fragmentQueue.removeCallbacks(fragmentTimeout);
        fragmentQueue=null;fragmentUntil=Long.MAX_VALUE;
    }
    private synchronized void checkFragment(){
        if(stopped||fragmentValid())return;
        // Revoke buffered speech before clearing the elapsed-time gate.
        interruptions++;
        event(Kodiak.CANCEL);
        clearFragment();
    }
    private synchronized void trackFragment(Kodiak parser,android.os.Handler deadlines){
        if(stopped||!pttDown||!parser.partial()){clearFragment();return;}
        if(fragmentQueue!=null)return; // Further bytes cannot extend this frame.
        fragmentQueue=deadlines;
        fragmentUntil=parser.startedAt()+1000;
        deadlines.postDelayed(fragmentTimeout,Math.max(0,fragmentUntil-android.os.SystemClock.elapsedRealtime()));
    }
    void receive(Kodiak parser,byte[] bytes,OutputStream out,android.os.Handler deadlines)throws IOException{
        receive(parser,bytes,bytes.length,out,deadlines);
    }
    private void receive(Kodiak parser,byte[] buffer,int length,OutputStream out,android.os.Handler deadlines)throws IOException{
        // Stamp the socket read before copying or waiting on the UI. A call
        // or handoff can retire this generation while the reader is blocked.
        long generation=inputGeneration;
        long receivedAt=SystemClock.elapsedRealtime();
        byte[] bytes=length==buffer.length?buffer:Arrays.copyOf(buffer,length);
        ArrayList<Kodiak.Frame> batch=new ArrayList<>();
        synchronized(this){
            checkFragment();
            parser.read(bytes,receivedAt,generation,batch::add);
            if(fragmentQueue!=null){
                for(byte b:bytes)if(b==13){clearFragment();break;}
            }
        }
        // If a release or interruption is already in hand, even a fast main
        // thread must not start the earlier press. Keep the physical latch.
        int lastStop=-1,lastOrange=-1;
        for(int i=0;i<batch.size();i++){
            String code=batch.get(i).code;
            if("116".equals(code))lastOrange=i;
            if(Kodiak.CANCEL.equals(code)||Kodiak.TRUNCATED.equals(code)||"103".equals(code)||"100".equals(code)||"116".equals(code))lastStop=i;
        }
        orangePending=lastOrange>=0;
        for(int i=0;i<batch.size()&&!stopped;i++){
            Kodiak.Frame frame=batch.get(i);
            if("100".equals(frame.code))process(frame.code,out,deadlines);
            else event(frame.code,frame.receivedAt,i<lastStop,frame.generation);
            // The reader latch and orangeStop now protect queued callbacks.
            if(i==lastOrange)orangePending=false;
        }
        trackFragment(parser,deadlines);
    }
    // Own the candidate until validation succeeds, even if permission
    // changes during peer identification. Never close sockets under lock.
    boolean acceptPeer(Closeable peer,java.util.function.BooleanSupplier matches)throws IOException{
        long at=SystemClock.elapsedRealtime();
        Closeable listener=null;
        try{
            if(stopped||!matches.getAsBoolean())return false;
            synchronized(this){
                if(stopped||server==null)return false;
                listener=server;server=null;socket=peer;
            }
            // Listener cleanup may block. Arm the UI timeout first so
            // cancellation can close the peer while the reader is busy.
            accepted(at);
        }finally{
            if(listener==null)peer.close();
            else listener.close();
        }
        // A sleeping main queue may not have run the watchdog yet.
        return !initialExpired();
    }
    void readerEnded(){
        closedAt=SystemClock.elapsedRealtime();
        stopLink(true);
    }
    public void run(){
        try{
            if(android.os.Build.VERSION.SDK_INT>=31&&ui.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED)throw new SecurityException("Nearby devices permission required");
            BluetoothManager manager=ui.getSystemService(BluetoothManager.class);
            BluetoothAdapter a=manager==null?null:manager.getAdapter();
            if(a==null){issue=HandsetIssue.UNAVAILABLE;return;}
            if(!a.isEnabled()){issue=HandsetIssue.DISABLED;return;}
            BluetoothDevice target=null;
            int count=0;
            boolean otherMode=false;
            for(BluetoothDevice d:a.getBondedDevices()){
                String name=d.getName();
                if("OCW_RSM_KODIAK".equals(name)){count++;target=d;}
                else if("OCW_RSM_TPP".equals(name))otherMode=true;
            }
            HandsetIssue pairing=HandsetIssue.paired(count,otherMode);
            if(pairing!=null){issue=pairing;return;}
            if(stopped)return;
            String address=target.getAddress();
            BluetoothServerSocket listening=a.listenUsingRfcommWithServiceRecord("Relay voice",UUID.fromString("00001101-0000-1000-8000-00805f9b34fb"));
            server=listening;
            issue=null;
            ui.runOnUiThread(()->{
                if(this!=ui.link||stopped)return;
                ui.address=address;
                ui.event("listen");
            });
            BluetoothDevice paired=target;
            BluetoothSocket peer;
            while(true){
                if(stopped)return;
                BluetoothSocket candidate=listening.accept();
                if(acceptPeer(candidate,()->paired.equals(candidate.getRemoteDevice()))){
                    peer=candidate;break;
                }
            }
            if(stopped)return;
            InputStream in=peer.getInputStream();
            OutputStream out=peer.getOutputStream();
            android.os.Handler deadlines=new android.os.Handler(android.os.Looper.getMainLooper());
            Kodiak parser=new Kodiak();byte[] b=new byte[256];
            for(int n;!stopped && (n=in.read(b))!=-1;){
                receive(parser,b,n,out,deadlines);
            }
        }catch(SecurityException denied){issue=HandsetIssue.PERMISSION;}
        catch(Exception e){if(!stopped)android.util.Log.w("RelayVoice","Handset connection ended");}
        finally{
            readerEnded();
        }
    }
}
