package local.relay.voice;

import android.bluetooth.*;
import android.bluetooth.le.*;
import android.os.*;
import java.util.*;
import static android.content.pm.PackageManager.PERMISSION_GRANTED;

/** All connection state and button edges are serialized on Main's looper. */
final class BleButton {
    static final int PAIRED_ACCESS=396;
    static final UUID SERVICE=UUID.fromString("127face1-cb21-11e5-93d0-0002a5d5c51b");
    static final UUID MASK=UUID.fromString("0000beef-0000-1000-8000-00805f9b34fb");
    static final UUID TID_ANDROID_SERVICE=UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    static final UUID TID_ANDROID_KEY=UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private boolean tidAndroid;
    static final UUID TID_SERVICE=UUID.fromString("0000ff00-0000-1000-8000-00805f9b34fb");
    static final UUID TID_KEY=UUID.fromString("0000ff01-0000-1000-8000-00805f9b34fb");
    static final UUID CCC=UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    interface Background {
        long epoch();
        boolean blockedForPress();
        boolean permitted();
        String saved();
        BluetoothAdapter adapter();
        android.content.Context app();
        void lostBle();
        boolean ownsBle();
        void releasedDuringPause();
        void hold(String id,boolean down);
    }
    volatile Main ui;
    private volatile Background away;
    void detach(Background next){
        if(callbacks!=null)callbacks.returnedAt=0;
        leavePanel();away=next;ui=null;panelEpoch++;
    }
    void attach(Main next){ui=next;away=null;panelEpoch++;}
    private long epoch(){
        Main current=ui;
        Background background=away;
        return current!=null?current.calls.epoch:background!=null?background.epoch():-1;
    }
    final Handler main=new Handler(Looper.getMainLooper());
    final BleMask mask=new BleMask();
    final Map<String,String> found=new LinkedHashMap<>();
    BluetoothLeScanner scanner;
    ScanCallback scan;
    BluetoothGatt client;
    private Events callbacks;
    volatile BluetoothGattCharacteristic control;
    boolean ready;
    int tidPresses,tidReleases,tidReports;
    String tidSubscription="Unknown",tidReport="";
    private boolean tidDown;
    private boolean checkOnRelease;
    boolean needsTidRelease(){return ready&&mask.tid&&!mask.armed;}
    // Retain an idle subscription across speaker/headset changes only.
    // Fence queued presses from the old route even if the link survives.
    void changingAudio(boolean keep){
        if(keep&&available()&&mask.tid&&!mask.held&&hold==null){
            interruptInput();
            return;
        }
        close();
    }
    volatile long panelEpoch;
    String status="Off",pending="";
    int retries;
    private long connectedUptime;
    long retryAt;
    private long retryStarted;
    private long resumeAfter;
    private static final long STABLE_MS=60000;
    private static final long SETUP_MS=12000;
    private long setupDue;
    enum Stage { IDLE, CONNECT, WAITING, DISCOVER, SUBSCRIBE, READ, READY }
    Stage stage=Stage.IDLE;
    BleButton(Main m){ui=m;}
    String saved(){return ui==null?away.saved():ui.controls.prefs.getString("aina","");}
    boolean permitted(){return Build.VERSION.SDK_INT<31||(ui==null?away.permitted():ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")==PERMISSION_GRANTED);}
    boolean page(){return ui!=null&&ui.journal.page!=null&&ui.journal.page.page==SettingsPage.BLE;}
    void show(String text){
        status=text;
        if(ui==null||ui.isDestroyed())return;
        if(page()||ui.journal.page!=null&&ui.journal.page.page==SettingsPage.KEYS)ui.journal.page.render();
        ui.update();
    }
    // A posted click can outlive the row, its GATT attempt or the Activity.
    // Keep this separate from panelEpoch: radio interruptions invalidate
    // PTT gestures but must leave the visible setup controls usable.
    private long panelRevision;
    private void row(SettingsPage s,String label,String description,Runnable action){
        long revision=panelRevision,deadline=retryAt;
        BluetoothGatt connection=client;
        ScanCallback discovery=scan;
        String remote=saved();
        s.row(label,description,()->{
            if(!page()||ui.journal.page!=s||revision!=panelRevision||connection!=client||
                    discovery!=scan||deadline!=retryAt||!remote.equals(saved()))return;
            action.run();
        });
    }
    void settings(SettingsPage s){
        panelRevision++;
        s.section("TID-MIC or AINA Smart Button");
        s.note(ready?connectedStatus():status);
        if(ready&&mask.tid){
            s.note("PTT notifications: "+tidSubscription+"  ·  Reports "+tidReports+tidReport+(tidAndroid?" · FFE1":" · FF01"));
            s.note("This connection  ·  Presses "+tidPresses+"  ·  Releases "+tidReleases);
            if(needsTidRelease())s.note("Tap and release once here. This page never transmits.");
        }
        if(ready&&!saved().isEmpty()){
            boolean armed=mask.armed;
            row(s,"Reconnect button","After transmitting, retry PTT without forgetting the button",()->{
                // A saved button can stop reporting even after a successful
                // arming tap. Never let a stale row reset a different hold.
                if(!ready||armed!=mask.armed||saved().isEmpty())return;
                if(!ui.ready){show("Start audio before reconnecting.");return;}
                if(ui.echo.active||"ble".equals(ui.controls.owner))return;
                resetClient();
                if(!permitted()){
                    show("Allow Nearby devices to reconnect the button.");
                    ui.requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"},391);
                }else start();
            });
        }
        if((retryAt!=0||client!=null)&&saved().isEmpty()){
            s.note("Stay here until the button connects. Leaving cancels setup.");
            row(s,"Cancel","Stop connecting this button",()->{close();show("Off");});
        }else if(!saved().isEmpty()||client!=null){
            if(client==null||stage==Stage.WAITING)row(s,"Reconnect","Try the saved button again",()->{
                if(!ui.ready)show("Start audio before reconnecting.");
                else if(!permitted())ui.requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"},391);
                else {if(stage==Stage.WAITING)resetClient();start();}
            });
            row(s,"Forget button","Stop using this remote",()->{ui.controls.prefs.edit().remove("aina").apply();close();show("Off");});
        }else{
            if(scan==null)row(s,"Check paired buttons","Use a paired button without scanning",this::paired);
            if(Build.VERSION.SDK_INT<31&&scan==null){
                s.note("For nearby search only, Android 10 and 11 require Location to be on and location permission.");
            }
            if(scan==null)row(s,"Find a button","Search nearby for 12 seconds",this::find);
            else row(s,"Stop searching","End discovery",()->{stopScan();show("Search stopped");});
            // Numbers describe only this list. Keep the actual address out
            // of both the visible row and its TalkBack description.
            Map<String,Integer> counts=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for(String name:found.values())counts.merge(name,1,Integer::sum);
            if(counts.size()<found.size())
                s.note("Numbers apply only to this list. If unsure, turn off the other buttons, wake yours and use Find a button. Test PTT here before returning Home.");
            Map<String,Integer> positions=new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            for(Map.Entry<String,String> e:found.entrySet()){
                String address=(e.getValue().startsWith("TID-MIC")?"tid:":"")+e.getKey();
                String label=e.getValue();
                if(counts.get(label)>1)label+=" · Button "+positions.merge(label,1,Integer::sum);
                row(s,label,"Connect this button",()->{stopScan();found.clear();retries=0;connect(address);});
            }
        }
        s.section("How it works");
        s.note("TID-MIC · Pair audio in Android Bluetooth settings, then select the matching number here. Tap and release PTT once here after each connection. Normal calls use your transmit timer (up to 180 seconds). Echo tests stop after 10 seconds.");
        boolean only=ui.journal.prefs.getBoolean("tidMicToneOnly",false);
        s.item("Use TID-MIC tone only","Leave off unless the handset makes its own beep",only,()->s.toggle("tidMicToneOnly",!only));
        s.note("The mic can beep even on a busy channel. Check Conduit before speaking.");
        s.note("AINA · Wake your button and match the ASB number before connecting. Release all buttons once. Hold PTT1 to talk using your selected microphone and speaker. Other keys are ignored.");
        s.note("Press and release PTT on this page to check the button without transmitting. Forget button removes the saved remote.");
    }
    void permissionResult(int[] results){
        if(!page()||client!=null||scan!=null)return;
        if(Build.VERSION.SDK_INT<31){
            if(!saved().isEmpty())return;
            if(results.length==1&&results[0]==PERMISSION_GRANTED&&locationAllowed())find();
            else show("Nearby search needs location permission. You can still check paired buttons.");
            return;
        }
        boolean restore=!saved().isEmpty();
        if(results.length!=(restore?1:2)){show("Nearby devices access is required.");return;}
        for(int result:results)if(result!=PERMISSION_GRANTED){
            show("Allow Nearby devices in Android settings to use Bluetooth PTT.");return;
        }
        if(restore)start();else find();
    }
    void enterPanel(){panelEpoch++;}
    void leavePanel(){
        panelRevision++;panelEpoch++;pauseScan();
        // A queued baseline must not enroll a new transmitter control
        // after the operator has left setup. Keep saved remotes alive.
        if((retryAt!=0||client!=null)&&saved().isEmpty())close();
    }
    void pauseScan(){
        if(scan==null)return;
        stopScan();found.clear();show("Search stopped. Tap Find a button to try again.");
    }
    void stopScan(){
        ScanCallback old=scan;scan=null;
        main.removeCallbacks(endScan);
        if(old!=null)try{scanner.stopScan(old);}catch(SecurityException ignored){}catch(RuntimeException ignored){}
        scanner=null;
    }
    final Runnable endScan=()->{stopScan();show(found.isEmpty()?"No button found. Check Bluetooth and wake the button.":"Choose your button");};
    BluetoothAdapter adapter(){return ui==null?away.adapter():ui.getSystemService(BluetoothManager.class).getAdapter();}
    private boolean locationAllowed(){
        return ui.checkSelfPermission("android.permission.ACCESS_FINE_LOCATION")==PERMISSION_GRANTED;
    }
    private static boolean matches(String name){
        return name!=null&&name.matches("(?:ASB|TID-MIC)[0-9A-Fa-f]{6}");
    }
    void pairedResult(int[] results){
        if(!page()||client!=null||scan!=null||!saved().isEmpty())return;
        if(results.length==1&&results[0]==PERMISSION_GRANTED&&permitted())paired();
        else show("Allow Nearby devices to check paired buttons.");
    }
    // Listing bonded devices needs no scan or location permission.
    // Show candidates only. The operator must select one for GATT validation.
    void paired(){
        if(!page()||client!=null||scan!=null||!saved().isEmpty())return;
        if(!permitted()){
            ui.requestPermissions(new String[]{"android.permission.BLUETOOTH_CONNECT"},PAIRED_ACCESS);
            return;
        }
        if(!ui.ready){show("Start audio before connecting a button.");return;}
        stopScan();found.clear();
        try{
            BluetoothAdapter a=adapter();
            if(a==null||!a.isEnabled()){show("Turn on Bluetooth and try again.");return;}
            for(BluetoothDevice d:a.getBondedDevices()){
                String name=d.getName();
                if(matches(name))found.put(d.getAddress(),name);
            }
            show(found.isEmpty()?"No paired buttons. Try Find a button.":"Choose your button");
        }catch(SecurityException denied){found.clear();show("Android blocked access to paired buttons.");}
        catch(RuntimeException error){found.clear();show("Cannot read paired buttons. Check Bluetooth.");}
    }
    private boolean scanAllowed(){
        return Build.VERSION.SDK_INT<31?locationAllowed():
            permitted()&&ui.checkSelfPermission("android.permission.BLUETOOTH_SCAN")==PERMISSION_GRANTED;
    }
    private void scanDenied(){
        stopScan();found.clear();
        show(Build.VERSION.SDK_INT<31?"Allow Location to search nearby.":"Allow Nearby devices to search.");
    }
    private void scanResult(ScanResult result){
        if(!page()||result==null||found.size()>=12)return;
        String name,address;
        try{
            // Permission can change while a result is queued on the main thread.
            if(!scanAllowed()){scanDenied();return;}
            name=result.getScanRecord()==null?null:result.getScanRecord().getDeviceName();
            // Some advertisements omit the local name after audio pairing.
            if(name==null||name.isEmpty())name=result.getDevice().getName();
            if(!matches(name))return;
            address=result.getDevice().getAddress();
        }catch(SecurityException denied){
            scanDenied();return;
        }catch(RuntimeException unavailable){
            stopScan();found.clear();show("Search interrupted. Check Bluetooth and try again.");
            return;
        }
        if(address!=null&&found.putIfAbsent(address,name)==null)show("Choose your button");
    }
    void find(){
        if(!page()||!ui.ready){show("Start audio before connecting a button.");return;}
        if(client!=null||!saved().isEmpty())return;
        if(!scanAllowed()){
            ui.requestPermissions(Build.VERSION.SDK_INT<31?new String[]{"android.permission.ACCESS_FINE_LOCATION"}:
                new String[]{"android.permission.BLUETOOTH_SCAN","android.permission.BLUETOOTH_CONNECT"},391);
            return;
        }
        stopScan();found.clear();
        try{
            scanner=adapter().getBluetoothLeScanner();
            if(scanner==null){show("Turn on Bluetooth and try again.");return;}
            scan=new ScanCallback(){
                public void onScanFailed(int error){main.post(()->{if(scan==this){stopScan();show("Search failed. Wait a moment and try again.");}});}
                public void onScanResult(int type,ScanResult r){
                    main.post(()->{if(scan==this)scanResult(r);});
                }
            };
            scanner.startScan(scan);main.postDelayed(endScan,12000);show("Searching nearby…");
        }catch(SecurityException denied){scanDenied();}
        catch(RuntimeException e){stopScan();show(Build.VERSION.SDK_INT<31?"Check Bluetooth and Location.":"Check Bluetooth and Nearby devices access.");}
    }
    private Runnable stopPower;
    private boolean waitingForPower;
    // Registration can fail while the adapter is off, leaving no GATT
    // callback to report its return. Retry on uptime only. Each attempt
    // also samples current power so a missed broadcast cannot strand PTT.
    private static final long[] POWER_DELAYS={1000,4000,15000};
    private int powerRetries;
    // Registration may have missed the only screen-on broadcast. Recheck
    // elapsed deadlines as well as adapter state when the retry runs.
    final Runnable retryPower=this::wakeOrPower;
    private void cancelPowerRetry(){
        main.removeCallbacks(retryPower);
        powerRetries=0;
    }
    private void observePower(){
        if(stopPower!=null||saved().isEmpty()||!permitted())return;
        stopPower=BluetoothPower.listen(ui==null?away.app():ui.getApplicationContext(),this::wakeOrPower);
        if(stopPower!=null)cancelPowerRetry();
        else if(powerRetries<POWER_DELAYS.length&&!main.hasCallbacks(retryPower))
            main.postDelayed(retryPower,POWER_DELAYS[powerRetries++]);
    }
    private boolean poweredDown(){
        try{
            BluetoothAdapter local=adapter();
            return local!=null&&!local.isEnabled();
        }catch(RuntimeException unavailable){return false;}
    }
    private void waitForPower(){
        resetClient();
        waitingForPower=true;
        show("Bluetooth off · Waiting for Bluetooth");
    }
    private void permissionLost(){
        close();retries=0;
        show("Allow Nearby devices in Android settings.");
    }
    // Return true if the previous setup, hold or retry must be discarded.
    private boolean reconcilePower(){
        if(saved().isEmpty()||ui!=null&&(!ui.ready||ui.journal.companion()))return false;
        if(!permitted()){
            permissionLost();
            return true;
        }
        observePower();
        if(poweredDown()){
            if(!waitingForPower)waitForPower();
            return true;
        }
        if(!waitingForPower)return false;
        waitingForPower=false;retries=0;connect(saved());
        return true;
    }
    // Broadcast delivery and GATT disconnects can both be delayed while
    // the screen is away. Reconcile before trusting an inherited hold or
    // timer, and retry a missed observer registration without polling.
    void resume(){
        long at=SystemClock.elapsedRealtime();
        // A GATT loss may already have fenced PTT while its cleanup is
        // queued behind this Activity resume. Let that callback finish first.
        if(callbacks!=null&&callbacks.disconnected)callbacks.returnedAt=at;
        if(wakeOrPower()||client!=null||ui==null)return;
        if(retries==0){if(permitted())start();return;}
        retryOnReturn(at);
    }
    private void retryOnReturn(long at){
        // After repeated short links, allow one probe on a later return
        // to Conduit. Do not renew the retry budget or add a wake timer.
        if(resumeAfter!=0&&at>=resumeAfter&&client==null&&ui!=null&&ui.visible&&ui.ready&&permitted()&&
                !ui.journal.companion()&&!pending.isEmpty()&&pending.equals(saved()))
            connect(pending);
    }
    // The radio can stay in the service when Android wakes to another
    // app. Rebase only existing work. A wake never replenishes retries.
    private boolean wakeOrPower(){
        if(reconcilePower())return true;
        if(setupDue!=0){
            scheduleSetup();
            return true;
        }
        if(mask.held){
            main.removeCallbacks(watch);
            watch.run();
            return true;
        }
        if(retryAt!=0){
            // Handler delays pause in deep sleep. Honor the original elapsed
            // deadline on wake without acquiring a wake lock for the remote.
            main.removeCallbacks(retry);
            main.postDelayed(retry,Math.max(0L,retryAt-SystemClock.elapsedRealtime()));
            return true;
        }
        return false;
    }
    void start(){
        if(!saved().isEmpty()&&client==null&&ui.ready&&!ui.journal.companion()){
            retries=0;connect(saved());
        }
    }
    final Runnable retry=this::retryConnection;
    void retryConnection(){
        String address=saved();
        if(address.isEmpty()&&retryAt!=0&&page())address=pending;
        retryAt=0;
        if(client==null&&(ui==null||ui.ready)&&!address.isEmpty())connect(address);
    }
    // Handler time pauses in deep sleep. Keep one elapsed deadline across
    // connect, discovery, subscription and the neutral-state read.
    final Runnable timeout=this::scheduleSetup;
    private boolean setupExpired(){
        if(callbacks!=null&&callbacks.disconnected)return true;
        if(setupDue==0||SystemClock.elapsedRealtime()<setupDue)return false;
        fail("Button connection timed out");
        return true;
    }
    private void scheduleSetup(){
        main.removeCallbacks(timeout);
        if(setupDue!=0&&!setupExpired())
            main.postDelayed(timeout,Math.max(0,setupDue-SystemClock.elapsedRealtime()));
    }
    void connect(String address){connect(address,false);}
    private void connect(String address,boolean automatic){
        if(ui!=null&&!ui.ready||client!=null)return;
        resumeAfter=retryAt=0;main.removeCallbacks(retry);
        if(Build.VERSION.SDK_INT>=31&&(ui!=null?ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PERMISSION_GRANTED:!away.permitted())){
            permissionLost();return;
        }
        pending=address;
        // Retain the selected profile across service handoff and restart.
        // Never guess TID-MIC from a generic FF00 service alone.
        mask.tid=address.startsWith("tid:");
        if(mask.tid)address=address.substring(4);
        if(!saved().isEmpty()){
            observePower();
            if(poweredDown()){waitForPower();return;}
        }
        waitingForPower=false;
        stage=automatic?Stage.WAITING:Stage.CONNECT;
        try{
            setupDue=automatic?0:SystemClock.elapsedRealtime()+SETUP_MS;
            callbacks=new Events();
            client=adapter().getRemoteDevice(address).connectGatt(ui==null?away.app():ui.getApplicationContext(),automatic,callbacks,BluetoothDevice.TRANSPORT_LE);
            if(client==null){fail("Cannot connect");return;}
            show(automatic?"Waiting for saved button · Wake it nearby":"Connecting…");scheduleSetup();
        }catch(RuntimeException e){fail("Check Bluetooth and Nearby devices access");}
    }
    void close(){
        resumeAfter=0;
        cancelPowerRetry();
        Runnable remove=stopPower;
        stopPower=null;
        waitingForPower=false;
        try{resetClient();}
        finally{if(remove!=null)remove.run();}
    }
    private void retirePress(){
        // First fence the worker, including any tail from an earlier release.
        // Drop ownership on the main thread before entering Bluetooth APIs.
        generation++;hold=null;
        if(ownsButton())release();
    }
    private void resetClient(){
        retirePress();
        stopScan();found.clear();
        retryAt=setupDue=0;main.removeCallbacks(retry);main.removeCallbacks(timeout);main.removeCallbacks(watch);
        tidPresses=tidReleases=tidReports=0;tidDown=false;tidAndroid=false;checkOnRelease=false;
        tidSubscription="Unknown";tidReport="";
        stage=Stage.IDLE;BluetoothGatt old=client;client=null;callbacks=null;ready=false;control=null;mask.reset();
        if(old!=null)try{old.close();}catch(SecurityException ignored){}catch(RuntimeException ignored){}
        status=saved().isEmpty()?"Off":"Disconnected";
    }
    void release(){
        if(ui==null){away.lostBle();return;}
        if("ble".equals(ui.controls.owner)){
            ui.controls.owner="";ui.echo.edge(false);
            if(ui.echo.active||"ble".equals(ui.source))ui.cancel();
        }
    }
    void fail(String why){fail(why,false,SystemClock.elapsedRealtime(),SystemClock.uptimeMillis());}
    private void fail(String why,boolean changed,long failedAt,long failedUptime){
        // A local failure can precede the GATT disconnect. Permission and
        // power queries below can block before resetClient gets control.
        retirePress();
        // Flapping peripherals may complete a handshake on every attempt.
        // Require awake time for an idle link. Keep elapsed deadlines for
        // retries and the separate successful press/release recovery below.
        if(ready&&failedUptime-connectedUptime>=STABLE_MS)retries=0;
        if(!permitted()){permissionLost();return;}
        if(!saved().isEmpty()&&poweredDown()){waitForPower();return;}
        // Only a missing link qualifies. A flapping connection, invalid
        // service or failed automatic attempt must not trigger another wait.
        boolean absent=stage==Stage.CONNECT&&client!=null&&!changed;
        resetClient();
        // During first setup the address is not saved until a valid read.
        boolean pairing=changed&&page()&&!pending.isEmpty();
        if((pairing||!saved().isEmpty())&&(ui==null||ui.ready)&&permitted()&&retries<3){
            if(retries==0)retryStarted=failedAt;
            // The GATT thread already revoked the press at failedAt. Count
            // queue latency and sleep toward this one retry, never the next.
            retryAt=failedAt+(2000L<<retries++);
            main.postDelayed(retry,Math.max(0L,retryAt-SystemClock.elapsedRealtime()));
            show(why+" · Retrying…");
        }else if(absent&&retries==3&&!saved().isEmpty()&&(ui==null||ui.ready)){
            // Let Android wait for the saved peripheral without a retry loop.
            connect(saved(),true);
        }else{
            if(retries==3&&!saved().isEmpty())resumeAfter=failedAt+STABLE_MS;
            show(why);
        }
    }
    // The last GATT notification can outrun both adapter-off and disconnect
    // callbacks. Check at the edges and on the existing hold deadline only.
    private boolean buttonPowered(){
        if(!permitted()){permissionLost();return false;}
        try{
            BluetoothAdapter local=adapter();
            if(local!=null){
                // A disconnect or service change can arrive while the adapter
                // query blocks. Let its queued callback own cleanup and retry.
                boolean enabled=local.isEnabled();
                // Access can change during the adapter query. Revoke both
                // the live hold and any pending release before dispatch.
                if(!permitted()){permissionLost();return false;}
                if(enabled)return callbacks==null||!callbacks.disconnected;
                // A first-time remote has no saved address or power observer.
                if(saved().isEmpty())fail("Turn on Bluetooth and reconnect the button.");
                else waitForPower();
                return false;
            }
        }catch(RuntimeException unavailable){/* Reconnect on a fresh baseline. */}
        if(callbacks==null||!callbacks.disconnected)fail("Bluetooth unavailable");
        return false;
    }
    final Runnable watch=new Runnable(){
        public void run(){
            // A queued disconnect owns the retry and its failure timestamp.
            // A wake or heartbeat timeout must not turn it into a later loss.
            if(!mask.held||callbacks!=null&&callbacks.disconnected||client!=null&&!buttonPowered())return;
            long left=mask.remaining(SystemClock.elapsedRealtime());
            if(left==0){
                // TID-MIC is silent while held. AINA can have an all-up
                // already queued behind this wake. Cancel immediately in
                // either case, leaving the queued release to rearm PTT.
                Hold current=hold;
                if(mask.tid||current!=null&&current.releasePending()){
                    expireHold();showState();
                }else fail("Button stopped responding");
                return;
            }
            main.postDelayed(this,left);
        }
    };
    // Only the main thread interprets masks. The microphone worker reads
    // the deadline and raw stop counter even if main is still busy.
    private volatile Hold hold;
    private volatile long generation;
    void interruptInput(){
        // Invalidate captured holds and queued down events together. Keep
        // tracking the remote's heartbeat until release or actual expiry.
        generation++;
        panelEpoch++;
    }
    private final class Hold implements PttInput {
        final long session=generation;
        // A down may have waited across a route change. Track its release
        // and heartbeats without granting a microphone or tail permit.
        final boolean currentAtDispatch;
        private final long received;
        public long receivedAt(){return received;}
        final boolean ownTone=mask.tid;
        public boolean hasOwnTone(){return ownTone;}
        // Start the tail deadline on the Bluetooth thread. A stalled UI,
        // adapter query or encoder must not defer speech indefinitely.
        private volatile long finishBefore=Long.MAX_VALUE;
        private boolean released;
        synchronized void releaseNormally(){
            released=SystemClock.elapsedRealtime()<until;
        }
        public synchronized boolean canFinish(){
            if(!currentAtDispatch||generation!=session||source!=null&&(source.disconnected||source.lastDown>sequence||source.invalidThrough>=sequence))return false;
            long now=SystemClock.elapsedRealtime();
            return now<finishBefore&&(released||hold==this&&now<until);
        }
        final Events source;
        final long sequence;
        private long until;
        boolean releasePending(){
            return source!=null&&source.stops>sequence&&source.invalidThrough<sequence;
        }
        Hold(Events source,long sequence,long now,boolean currentAtDispatch){
            received=now;
            this.currentAtDispatch=currentAtDispatch;
            this.source=source;this.sequence=sequence;
            until=now+mask.remaining(now);
        }
        // A report can sit on the main queue past the deadline seen by
        // the microphone worker. Never extend a hold across that gap.
        synchronized boolean renew(long deadline){
            if(SystemClock.elapsedRealtime()>=until)return false;
            until=deadline;
            return true;
        }
        public synchronized boolean getAsBoolean(){
            return currentAtDispatch&&generation==session&&hold==this&&SystemClock.elapsedRealtime()<until&&
                (source==null||!source.disconnected&&source.stops==sequence);
        }
    }
    PttInput press(){return hold;}
    boolean available(){return ready&&mask.armed;}
    String connectedStatus(){
        if(mask.tid)return !mask.armed?"Connected · Tap and release PTT to enable":mask.held?"Connected · PTT pressed":"Connected · PTT ready";
        return !mask.armed?"Connected · Release all buttons":mask.held?"Connected · PTT1 pressed":"Connected · PTT1 ready";
    }
    void showState(){show(connectedStatus());}
    void report(byte[] value,long at,long epoch,long panel){
        report(value,at,epoch,panel,null,0);
    }
    private boolean ownsButton(){
        return ui==null?away.ownsBle():"ble".equals(ui.controls.owner);
    }
    private void checkHangup(){
        if(ui==null)away.releasedDuringPause();
        else ui.calls.released();
    }
    private void expireHold(){
        // Waking can run the watchdog ahead of a queued release. Retain
        // only the missed-hangup check, never the microphone permit.
        checkOnRelease=hold!=null&&!ownsButton();
        mask.reset();hold=null;main.removeCallbacks(watch);release();
    }
    private void cancelReport(boolean allUp){
        // Even an expired hold can end a press ignored during a phone call.
        // Cancel it before checking for a missed hangup. Never grant a TX tail.
        boolean pending=checkOnRelease||hold!=null&&!ownsButton();
        boolean check=allUp&&pending;
        checkOnRelease=!allUp&&pending;
        hold=null;main.removeCallbacks(watch);release();
        if(check)checkHangup();
    }
    private void report(byte[] value,long at,long epoch,long panel,Events source,long sequence){
        if(value==null||value.length!=1){fail("Invalid or late button report");return;}
        boolean late=SystemClock.elapsedRealtime()-at>=BleMask.LIMIT;
        int keys=value[0]&(mask.tid?255:127);
        if(late&&keys>1){
            fail("Invalid or late button report");return;
        }
        boolean changed=false;
        if(mask.tid&&(value[0]==0||value[0]==1)){
            // FF01 repeats its release. Count transitions, including the
            // initial arming tap, without granting permission to transmit.
            if(value[0]==1&&!tidDown){tidPresses++;tidDown=true;changed=true;}
            else if(value[0]==0&&tidDown){tidReleases++;tidDown=false;changed=true;}
        }
        // A queued report is different from a missing heartbeat. Cancel
        // the old hold and keep the subscription. Only all-up can rearm,
        // including AINA releases with the high heartbeat bit set.
        if(late){
            if(source!=null&&!buttonPowered())return;
            // Even a stale down or heartbeat can be followed by the first
            // all-up after an unreported hangup. Keep only the recheck.
            if(keys==1&&mask.armed&&!ownsButton())checkOnRelease=true;
            mask.reset();cancelReport(keys==0);
            if(keys==0)mask.report(value,at);
            showState();
            return;
        }
        boolean armed=mask.armed,held=mask.held;
        switch(mask.report(value,at)){
        case PRESS:
            if(source!=null&&!buttonPowered())return;
            // Consume an interrupted edge without letting a later heartbeat re-key.
            hold=new Hold(source,sequence,at,panel==panelEpoch&&epoch==epoch());
            boolean allowed=hold.getAsBoolean()&&!page()&&
                (ui==null?!away.blockedForPress():!ui.calls.active);
            // The service may have waited for Android to report call state.
            if(source!=null&&ui==null&&!permitted()){permissionLost();return;}
            // Match the side key and Motorola down-edge budget. Adapter and
            // call checks can block while a release reaches the GATT thread.
            // Only a new all-up report may rearm a stale down.
            if(SystemClock.elapsedRealtime()-at>1000){
                expireHold();
                break;
            }
            if(allowed&&hold.getAsBoolean()){
                if(ui==null)away.hold("ble",true);
                else ui.controls.hold("ble",true);
            }
            // Check at the actual heartbeat deadline instead of polling. A
            // newer heartbeat can extend it when this callback runs.
            main.postDelayed(watch,mask.remaining(SystemClock.elapsedRealtime()));break;
        case RELEASE:
            if(source!=null&&!buttonPowered())return;
            // The adapter check can itself cross the late-report limit.
            // Keep the neutral state so a fresh press works immediately.
            if(SystemClock.elapsedRealtime()-at>=BleMask.LIMIT){
                cancelReport(true);
                break;
            }
            Hold ended=hold;
            if(ended!=null)ended.releaseNormally();
            hold=null;main.removeCallbacks(watch);
            // A press can reach the controls while a different PTT is held.
            // Check ownership before release, even after a service transfer.
            boolean owned=ownsButton();
            // A long absence can consume all three retries. Once a new
            // hold actually reached the controls and ended normally, allow
            // another recovery cycle, at most once per minute. An arming
            // tap, call interruption or dropped hold cannot restore retries.
            if(retries>0&&owned&&ended!=null&&ended.canFinish()&&at-retryStarted>=STABLE_MS)
                retries=0;
            if(ui==null)away.hold("ble",false);
            else ui.controls.hold("ble",false);
            if(ended!=null&&!owned)checkHangup();
            break;
        case LOST:
            if(mask.armed&&source!=null&&!buttonPowered())return;
            cancelReport(mask.armed);break;
        default:
            if(checkOnRelease&&keys==0){
                checkOnRelease=false;
                checkHangup();
            }
            if(mask.held&&hold!=null&&!hold.renew(at+mask.remaining(at))){
                expireHold();
            }
            break;
        }
        if(ready&&(armed!=mask.armed||held!=mask.held||changed&&page())){
            if(page()||armed!=mask.armed)showState();
            else status=connectedStatus();
        }
    }
    final class Events extends BluetoothGattCallback {
        // One callback instance per GATT connection. Invalidate queued down
        // edges immediately, but still deliver releases to the current owner.
        private volatile long stops,lastDown,invalidThrough=-1;
        private volatile boolean disconnected;
        // Snapshot on the GATT thread. An AINA heartbeat can arrive
        // while main is validating the read, just like a TID setup tap.
        private volatile boolean acceptingReports;
        private volatile BluetoothGattDescriptor checkingTid;
        // A complete tap can establish neutral during enrollment or automatic
        // recovery of the same saved button. Never replay a down across setup.
        private boolean acceptsTap(){
            return page()||retries>0&&!pending.isEmpty()&&pending.equals(saved());
        }
        // These fields belong to this GATT client and run on the UI thread.
        private long returnedAt;
        private long setupPress=-1,setupRelease=-1,setupPanel,setupEpoch;
        private boolean setupDown;
        private void setupReport(byte[] data,long at,long panel,long epoch){
            int key=data==null||data.length!=1?-1:data[0]&255;
            // A held key can repeat across panel changes. Only a release
            // allows another setup tap or a new timing window.
            if(key==1&&setupDown)return;
            setupDown=key!=0;
            if(key==1&&acceptsTap()&&panel==panelEpoch&&epoch==epoch()){
                setupPress=at;setupRelease=-1;setupPanel=panel;setupEpoch=epoch;
            }else if(key==0&&setupPress>=0&&setupPanel==panel&&setupEpoch==epoch){
                if(setupRelease<0)setupRelease=at;
            }else setupPress=setupRelease=-1;
        }
        void post(BluetoothGatt g,Runnable action){
            main.post(()->{if(client==g&&!disconnected&&!setupExpired())try{action.run();}catch(RuntimeException e){fail("Button connection lost");}});
        }
        // A service change invalidates the subscribed characteristic even if
        // the physical link remains up. Stop the worker before main dispatch
        // and rediscover on a fresh client so old reads cannot rearm PTT.
        private synchronized void invalidate(BluetoothGatt g,String reason,boolean changed){
            if(disconnected)return;
            disconnected=true;
            // Main queue latency after link loss cannot count toward stability.
            long failedAt=SystemClock.elapsedRealtime(),failedUptime=SystemClock.uptimeMillis();
            main.post(()->{
                if(client!=g)return;
                fail(reason,changed,failedAt,failedUptime);
                if(returnedAt!=0)retryOnReturn(returnedAt);
            });
        }
        @Override public void onServiceChanged(BluetoothGatt g){invalidate(g,"Button services changed",true);}
        public synchronized void onConnectionStateChange(BluetoothGatt g,int status,int state){
            if(status!=0||state!=BluetoothProfile.STATE_CONNECTED){invalidate(g,"Button disconnected",false);return;}
            long connected=SystemClock.elapsedRealtime();
            post(g,()->{
                if(Build.VERSION.SDK_INT>=31&&(ui!=null?ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PERMISSION_GRANTED:!away.permitted())){fail("Nearby devices access lost");return;}
                if(stage==Stage.WAITING){
                    // The peripheral already returned. Count queue delay
                    // against discovery, without restarting passive waiting.
                    setupDue=connected+SETUP_MS;
                    scheduleSetup();
                    if(client!=g)return;
                    show("Connecting…");
                }else if(stage!=Stage.CONNECT)return;
                if(client!=g||disconnected||setupExpired())return;
                stage=Stage.DISCOVER;
                if(!g.discoverServices())fail("Cannot discover button services");
            });
        }
        public void onServicesDiscovered(BluetoothGatt g,int status){
            post(g,()->{
                if(Build.VERSION.SDK_INT>=31&&(ui!=null?ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PERMISSION_GRANTED:!away.permitted())){fail("Nearby devices access lost");return;}
                if(stage!=Stage.DISCOVER)return;
                stage=Stage.SUBSCRIBE;
                BluetoothGattService service=g.getService(mask.tid?TID_SERVICE:SERVICE);
                control=service==null?null:service.getCharacteristic(mask.tid?TID_KEY:MASK);
                // The Samsung receives the same 01/00 edges on FFE1 while
                // FF01 acknowledges subscription but stays silent. Retain
                // FF01 for older remotes. Never combine two event streams.
                if(mask.tid){
                    BluetoothGattService androidService=g.getService(TID_ANDROID_SERVICE);
                    BluetoothGattCharacteristic key=androidService==null?null:androidService.getCharacteristic(TID_ANDROID_KEY);
                    if(key!=null&&(key.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)!=0&&key.getDescriptor(CCC)!=null){
                        control=key;tidAndroid=true;
                    }
                }
                BluetoothGattDescriptor d=control==null?null:control.getDescriptor(CCC);
                int props=BluetoothGattCharacteristic.PROPERTY_NOTIFY|(mask.tid?0:BluetoothGattCharacteristic.PROPERTY_READ);
                if(status!=0||d==null||(control.getProperties()&props)!=props||!g.setCharacteristicNotification(control,true)){
                    fail(mask.tid&&saved().isEmpty()?"No PTT control here. Wake the mic and try Find a button.":"No compatible PTT button found");return;
                }
                byte[] enable=BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                boolean ok=Build.VERSION.SDK_INT>=33?g.writeDescriptor(d,enable)==BluetoothStatusCodes.SUCCESS:d.setValue(enable)&&g.writeDescriptor(d);
                if(!ok)fail("Cannot enable button reports");
            });
        }
        private boolean subscriptionCurrent(){
            if(disconnected||!buttonPowered())return false;
            // Even the adapter power query can cross the setup deadline.
            return !disconnected&&!setupExpired();
        }
        public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status){
            post(g,()->{
                if(Build.VERSION.SDK_INT>=31&&(ui!=null?ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PERMISSION_GRANTED:!away.permitted())){fail("Nearby devices access lost");return;}
                if(stage!=Stage.SUBSCRIBE)return;
                if(status!=0||d.getCharacteristic()!=control||!CCC.equals(d.getUuid())){
                    fail("Cannot enable button reports");return;
                }
                if(mask.tid){
                    // Require an observed release before PTT on either TID channel.
                    if(!subscriptionCurrent())return;
                    // Verify the peripheral's CCC once. An ACK alone does not
                    // prove the mic will deliver events. This cannot arm PTT.
                    checkingTid=d;
                    try{tidSubscription=g.readDescriptor(d)?"Checking":"Unreadable";}
                    catch(RuntimeException ignored){tidSubscription="Unreadable";}
                    if(!"Checking".equals(tidSubscription))checkingTid=null;
                    // Starting the read can block in Android while the link
                    // changes. Recheck before saving the remote or accepting
                    // a setup tap that may have expired during that call.
                    if(!subscriptionCurrent())return;
                    mask.reset();
                    long now=SystemClock.elapsedRealtime();
                    if(setupPress>=0&&setupRelease>=setupPress&&now>=setupRelease
                            &&now-setupPress<BleMask.LIMIT
                            &&acceptsTap()&&panelEpoch==setupPanel&&epoch()==setupEpoch){
                        mask.report(new byte[]{0},now);
                        tidPresses=tidReleases=1;
                    }
                    subscribed();
                }else{
                    stage=Stage.READ;
                    if(!g.readCharacteristic(control))fail("Cannot read button state");
                }
            });
        }
        public void onDescriptorRead(BluetoothGatt g,BluetoothGattDescriptor d,int status){
            onDescriptorRead(g,d,status,d.getValue());
        }
        public synchronized void onDescriptorRead(BluetoothGatt g,BluetoothGattDescriptor d,int status,byte[] data){
            if(d==null||d!=checkingTid||disconnected)return;
            checkingTid=null;
            boolean ok=status==0&&data!=null&&data.length==2;
            // A confirmed disabled subscription can strand an active press.
            // Fence the worker immediately, before waiting for UI cleanup.
            // An unsupported read alone says nothing about delivery.
            if(ok&&(data[0]&1)==0){
                invalidate(g,"Button notifications disabled",true);
                return;
            }
            post(g,()->{
                if(!ready||!mask.tid||d.getCharacteristic()!=control||!CCC.equals(d.getUuid()))return;
                tidSubscription=ok?"On":"Unreadable";
                if(page())showState();
            });
        }
        private void subscribed(){
            setupDue=0;main.removeCallbacks(timeout);ready=true;
            connectedUptime=SystemClock.uptimeMillis();stage=Stage.READY;
            if(ui!=null)ui.controls.prefs.edit().putString("aina",pending).apply();
            acceptingReports=true;
            observePower();showState();
        }
        void input(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] v,boolean baseline){
            // Snapshot before taking the callback lock. A stalled report
            // belongs to the original call and panel, including its age.
            boolean beforeReady=!baseline&&!acceptingReports;
            long panel=panelEpoch,epoch=epoch(),at=SystemClock.elapsedRealtime();
            acceptInput(g,c,v==null?null:v.clone(),baseline,beforeReady,panel,epoch,at);
        }
        private synchronized void acceptInput(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] copy,
                boolean baseline,boolean beforeReady,long panel,long epoch,long at){
            if(beforeReady&&mask.tid&&c!=control)return;
            if(!baseline&&c==control){
                int keys=copy==null||copy.length!=1?-1:copy[0]&(mask.tid?255:127);
                if(keys==1){
                    // Revoke earlier releases before the main thread handles
                    // this press. A heartbeat keeps its own sequence valid.
                    lastDown=stops;
                }else{
                    long stopped=stops;
                    if(keys!=0)invalidThrough=stopped;
                    // Fence queued downs before reading the active hold.
                    stops=stopped+1;
                    if(keys==0){
                        Hold current=hold;
                        // Only the first up for this press. TID-MIC repeats
                        // neutral, and an old client can still notify us.
                        if(current!=null&&current.source==this&&current.sequence==stopped)
                            current.finishBefore=at+BleMask.LIMIT;
                    }
                }
            }
            long snapshot=stops;
            post(g,()->{
                if(Build.VERSION.SDK_INT>=31&&(ui!=null?ui.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")!=PERMISSION_GRANTED:!away.permitted())){fail("Nearby devices access lost");return;}
                if(mask.tid&&!baseline){
                    tidReports++;
                    boolean unrecognized=c!=control||copy==null||copy.length!=1||(copy[0]&255)>1;
                    tidReport=c!=control?" · Other source":copy==null?" · Empty":
                        copy.length!=1?" · "+copy.length+" bytes":
                        String.format(Locale.ROOT," · %02X",copy[0]&255);
                    if(page()&&ready&&unrecognized)showState();
                }
                if(c!=control)return;
                if(baseline){
                    if(stage!=Stage.READ)return;
                    // A neutral read can precede the power-off broadcast.
                    // The adapter query itself may outlast the setup window
                    // or overlap a disconnect on the Bluetooth thread.
                    if(!subscriptionCurrent())return;
                    if(copy==null||copy.length!=1||SystemClock.elapsedRealtime()-at>=BleMask.LIMIT){fail("Invalid initial button state");return;}
                    mask.initial(copy);subscribed();
                }else if(beforeReady&&mask.tid&&stage==Stage.SUBSCRIBE){
                    setupReport(copy,at,panel,epoch);
                }else if(beforeReady&&ready){
                    // A queued down from setup cannot key on Home, even if a
                    // preceding release armed the mask while the UI was busy.
                    if(copy==null||copy.length!=1||(copy[0]&(mask.tid?255:127))!=0){
                        mask.reset();showState();
                    }else report(copy,at,epoch,panel,this,snapshot);
                }else if(ready)report(copy,at,epoch,panel,this,snapshot);
                else if(stage==Stage.SUBSCRIBE||stage==Stage.READ)mask.beforeRead(copy);
            });
        }
        public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c){input(g,c,c.getValue(),false);}
        public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] v){input(g,c,v,false);}
        public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,int s){input(g,c,s==0?c.getValue():null,true);}
        public void onCharacteristicRead(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] v,int s){input(g,c,s==0?v:null,true);}
    }
}
