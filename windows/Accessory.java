package local.relay.voice;

import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.swing.*;

final class Accessory extends JPanel {
    final Conduit ui;
    final JComboBox<String> devices=new JComboBox<>();
    final JLabel status=new JLabel("Pair audio in Windows first, then find the PTT button.");
    final JLabel audioStatus=new JLabel("Select the microphone and speaker separately under Sound.");
    final JLabel count=new JLabel("Presses 0     Releases 0");
    final JButton use=new JButton("Enable button");
    final JButton useAudio=Conduit.button("Use TID audio",this::selectAudio);
    private int audioRequest;
    volatile boolean testing=true,physical;
    volatile Session owner;
    volatile TalkHold.Input source=TalkHold.Input.TID;
    volatile Process child;
    private Process discovery;
    private boolean scanning;
    String connectedChoice;
    volatile int generation;
    volatile long edgeNumber;
    volatile boolean ready;
    boolean needsRetest;
    volatile long testSince=Long.MAX_VALUE;
    static final class Recovery {
        final String choice;
        int attempts;
        long exhaustedAt=-1;
        javax.swing.Timer timer;
        volatile boolean subscribed;
        boolean ignoreHeld;
        Recovery(String choice){this.choice=choice;}
        int nextDelay(){
            if(attempts>=(choice.startsWith("T ")?5:3))return 0;
            return 1000<<attempts++;
        }
    }
    volatile Recovery recovery;
    private long returnedAt=-1;
    interface Launcher {Process start(String choice)throws IOException;}
    Launcher helperLauncher=this::launch;
    javax.swing.Timer opening;
    // Allow a replacement while one native process creation is still blocked.
    private final java.util.concurrent.Semaphore launchSlots=new java.util.concurrent.Semaphore(2);
    volatile long enabledAt;
    volatile int controllerKey;
    int downs,ups;
    Accessory(Conduit ui){
        super(new BorderLayout());this.ui=ui;
        var box=Conduit.panel(18);
        var list=new JPanel(new GridLayout(0,1,0,10));
        list.add(Conduit.label("Bluetooth and controller PTT",19,Skin.WHITE));
        devices.setRenderer(new DefaultListCellRenderer(){
            public Component getListCellRendererComponent(JList<?> list,Object value,int i,boolean selected,boolean focus){
                return super.getListCellRendererComponent(list,deviceLabel(Objects.toString(value,"")),i,selected,focus);
            }
        });
        devices.setPreferredSize(new Dimension(180,34));
        devices.setToolTipText("Choose a BLE button, HID switch or game controller. Set audio under Sound.");
        var row=new JPanel(new BorderLayout(10,0));row.add(devices);row.add(Conduit.button("Find devices",this::find),BorderLayout.EAST);list.add(row);
        var actions=new JPanel(new GridLayout(1,0,8,0));
        actions.add(Conduit.button("Connect & test",this::open));actions.add(use);actions.add(Conduit.button("Disconnect",this::close));list.add(actions);
        var counts=new JPanel(new BorderLayout(10,0));
        counts.add(count);counts.add(useAudio,BorderLayout.EAST);
        useAudio.setVisible(false);
        useAudio.setToolTipText("Select the microphone and speaker matching this TID-MIC number. Button testing is separate.");
        list.add(status);list.add(counts);list.add(audioStatus);
        devices.addActionListener(e->{
            audioRequest++;
            String choice=Objects.toString(devices.getSelectedItem(),"");
            if(testing&&connectedChoice!=null&&!connectedChoice.equals(choice))leaveSetup();
            devices.getAccessibleContext().setAccessibleName(choice.isEmpty()?"PTT device":"PTT device · "+deviceLabel(choice));
            audioCheck();
        });
        devices.getAccessibleContext().setAccessibleName("PTT device");
        list.add(new JLabel("Tap and release once here to test. This page never transmits."));
        list.add(new JLabel("AINA uses PTT1. Choose your mic and speaker under Sound."));
        list.add(new JLabel("HID or controller · Release all buttons, then tap your PTT."));
        use.setEnabled(false);
        use.addActionListener(e->{
            synchronized(this){
                if(!onPage()||!ready||physical||child==null||!child.isAlive()||
                        connectedChoice==null||!connectedChoice.equals(devices.getSelectedItem()))return;
                enabledAt=Master.now();testing=false;needsRetest=false;recovery=null;
            }
            devices.setEnabled(false);
            status.setText("Enabled • ready when connected");ui.desk.showPage(0);
        });
        box.add(list,BorderLayout.CENTER);add(box);
    }
    private static final java.util.regex.Pattern TID_AUDIO=java.util.regex.Pattern.compile(
        "(?i)\\bTID[- ]?MIC(?:[- ]?([0-9a-f]{6})\\b|\\b)");
    static String uniqueEndpoint(java.util.List<String> names,String suffix){
        String result=null;
        for(String name:names){
            var match=TID_AUDIO.matcher(name);
            if(!match.find()||!suffix.equalsIgnoreCase(match.group(1)))continue;
            if(result!=null||match.find())return null;
            result=name;
        }
        return result;
    }
    private void selectAudio(){
        String choice=Objects.toString(devices.getSelectedItem(),"");
        if(!onPage()||!choice.startsWith("T ")||!ble(choice))return;
        if(ui.session!=null){audioStatus.setText("Disconnect the radio before changing both devices.");return;}
        if(ui.desk.check.busy||ui.audioTests.capturing){audioStatus.setText("Finish the audio test first.");return;}
        int request=++audioRequest;
        String mic=ui.mic,speaker=ui.speaker;
        audioStatus.setText("Checking TID-MIC audio devices…");
        ui.checkHeadset(()->{
            if(request!=audioRequest||!onPage()||!choice.equals(devices.getSelectedItem())||
                ui.session!=null||ui.desk.check.busy||ui.audioTests.capturing||
                !Objects.equals(mic,ui.mic)||!Objects.equals(speaker,ui.speaker))return;
            var found=ui.detectedAudio;
            if(found==null)return;
            String suffix=choice.split(" ")[1].substring("TID-MIC".length());
            String input=uniqueEndpoint(found.inputs(),suffix),output=uniqueEndpoint(found.outputs(),suffix);
            if(input==null||output==null){
                audioStatus.setText("No unique mic and speaker pair · Choose under Sound");
                return;
            }
            ui.inputs.setSelectedItem(input);ui.outputs.setSelectedItem(output);
            audioCheck();
        });
    }
    static String endpoint(java.util.List<String> names,String selected,String suffix){
        boolean generic=false,found=false;
        for(String name:names){
            var match=TID_AUDIO.matcher(name);
            if(!match.find())continue;
            if(match.group(1)==null){generic=true;continue;}
            if(!suffix.equalsIgnoreCase(match.group(1)))continue;
            if(name.equals(selected))return "selected";
            found=true;
        }
        return found?"found":generic?"found · verify ID":"not found";
    }
    void audioCheck(){
        String choice=Objects.toString(devices.getSelectedItem(),"");
        useAudio.setVisible(choice.startsWith("T ")&&ble(choice));
        if(choice.isEmpty()){
            audioStatus.setText("Select the microphone and speaker separately under Sound.");
            return;
        }
        if(controller(choice)){
            audioStatus.setText("Button only · Choose audio under Sound");
            return;
        }
        if(choice.startsWith("A ")){
            audioStatus.setText("AINA controls PTT only · Release all buttons before testing");
            return;
        }
        var found=ui.detectedAudio;
        if(found==null||!ble(choice)){audioStatus.setText("Check audio devices under Sound");return;}
        String suffix=choice.split(" ")[1].substring("TID-MIC".length());
        audioStatus.setText("Mic "+endpoint(found.inputs(),ui.mic,suffix)+"    /    Speaker "+
            endpoint(found.outputs(),ui.speaker,suffix));
    }
    boolean onPage(){return ui.desk!=null&&ui.desk.page==3&&ui.desk.settings.getSelectedComponent()==this;}
    static boolean controller(String choice){return choice.startsWith("C ")||choice.startsWith("H ");}
    static boolean hid(String line){return line.matches("H HID-[0-9A-F]{4,8}-[0-9A-F]{4,8}-[0-9A-F]{1,16}");}
    static boolean ble(String line){
        return line.matches("(?:T (?i:TID-MIC)|A (?i:ASB))[0-9a-fA-F]{6} (?:P[0-9A-F]{64}|[BRU][0-9A-F]{12})");
    }
    static String deviceLabel(String choice){
        if(hid(choice))return "HID switch · "+choice.substring(6);
        String[] parts=choice.split(" ",3);
        if(parts.length!=3)return "";
        if(choice.startsWith("C "))return "Controller · "+parts[2]+" · "+parts[1].substring(1,9);
        if(!ble(choice))return "";
        String key=parts[2];
        // Only the helper needs the full address. Derive the displayed code
        // from the complete token so ordering and common prefixes do not matter.
        String code=UUID.nameUUIDFromBytes(key.getBytes(java.nio.charset.StandardCharsets.US_ASCII))
            .toString().substring(0,8).toUpperCase(Locale.ROOT);
        return (parts[0].equals("A")?"AINA · ":"")+parts[1]+(key.startsWith("P")?" · Paired · ":" · Nearby · ")+code;
    }
    void discovered(int ticket,String value){
        if(ticket!=generation||child!=null)return;
        if(!ble(value)&&!hid(value)&&!value.matches("C \\{[a-fA-F0-9-]{36}\\} .+"))return;
        for(int i=0;i<devices.getItemCount();i++)if(value.equals(devices.getItemAt(i)))return;
        devices.addItem(value);
    }
    Process launch(String command)throws IOException{
        var args=new ArrayList<String>();
        if(controller(command)){
            args.add(Path.of(System.getProperty("java.library.path"),"ConduitController.exe").toString());
            args.add(command.split(" ",3)[1]);
        }else{
            args.add(Path.of(System.getProperty("java.library.path"),"Bluetooth","ConduitBluetooth.exe").toString());
            args.addAll(Arrays.asList(command.split(" ")));
        }
        return new ProcessBuilder(args).redirectErrorStream(true).start();
    }
    void find(){
        if(!onPage())return;
        close();devices.removeAllItems();int ticket=generation;scanning=true;
        ui.inspectAudio();
        status.setText("Looking for BLE, HID and controller buttons…");
        Thread.ofVirtual().start(()->{
            boolean failed=false,bleFailed=false;
            for(String op:new String[]{"C list","H hid-list","list","scan"}){
                try{
                    if(ticket!=generation)return;
                    var p=launch(op);
                    synchronized(this){
                        if(ticket==generation)discovery=p;
                    }
                    if(ticket!=generation){retire(p);return;}
                    p.onExit().orTimeout(op.equals("scan")?12:5,java.util.concurrent.TimeUnit.SECONDS)
                        .exceptionally(error->{p.destroyForcibly();return p;});
                    try(var r=p.inputReader(java.nio.charset.StandardCharsets.UTF_8)){
                        for(String line;(line=r.readLine())!=null;){
                            String value=line;
                            SwingUtilities.invokeLater(()->discovered(ticket,value));
                        }
                    }
                    if(p.waitFor()!=0){
                        failed=true;
                        if(!controller(op))bleFailed=true;
                    }
                }catch(Exception e){failed=true;if(!controller(op))bleFailed=true;}
                finally{synchronized(this){if(ticket==generation)discovery=null;}}
            }
            String warning=bleFailed?"Check Windows Bluetooth · Scan incomplete":
                failed?"Device search incomplete · Try again":null;
            SwingUtilities.invokeLater(()->{
                if(ticket!=generation)return;
                scanning=false;
                status.setText(warning!=null?warning:devices.getItemCount()==0?
                    "No compatible button found":"Select your accessory and choose Connect & test");
            });
        });
    }
    void report(int ticket,String text){SwingUtilities.invokeLater(()->{if(generation==ticket)status.setText(text);});}
    static void retire(Process proc){
        if(proc==null)return;
        for(int attempt=0;attempt<2;attempt++){
            try{proc.destroyForcibly();return;}
            catch(RuntimeException ignored){/* Detached already. Retry once without depending on UI cleanup. */}
        }
    }
    void leaveSetup(){
        audioRequest++;
        if(!testing||(!scanning&&child==null&&recovery==null&&opening==null))return;
        close();
        count.setText("Presses 0     Releases 0");
        status.setText("Choose Connect & test to test the selected button");
    }
    void close(){
        audioRequest++;
        scanning=false;
        if(opening!=null){opening.stop();opening=null;}
        var pending=recovery;recovery=null;
        if(pending!=null&&pending.timer!=null)pending.timer.stop();
        Process previous,scan;
        synchronized(this){
            ++generation;testing=true;ready=false;physical=false;needsRetest=false;interruptPress();
            previous=child;child=null;connectedChoice=null;scan=discovery;discovery=null;
        }
        // The old generation can no longer key the radio. Windows may wait
        // for a pipe read during termination, so keep that wait off Swing.
        if(previous!=null)Thread.ofPlatform().daemon().start(()->retire(previous));
        if(scan!=null)Thread.ofPlatform().daemon().start(()->retire(scan));
        controllerKey=0;devices.setEnabled(true);use.setEnabled(false);status.setText("Disconnected");
    }
    String retestText(){
        var pending=recovery;
        if(pending==null||pending.exhaustedAt>=0)return "PTT device unavailable  ·  Retest  ›";
        return pending.subscribed?"PTT reconnected  ·  Retest  ›":"PTT reconnecting  ·  Details  ›";
    }
    void foreground(long now){
        returnedAt=now;
        var pending=recovery;
        if(pending==null||pending.exhaustedAt<0||now-pending.exhaustedAt<60_000)return;
        // A foreground return earns one probe, never another retry series.
        pending.exhaustedAt=-1;
        scheduleAttempt(pending,0);
        ui.desk.refresh();
    }
    void background(){returnedAt=-1;}
    void disconnected(int ticket,boolean enabled,String reason){
        disconnected(ticket,enabled,reason,Master.now());
    }
    void disconnected(int ticket,boolean enabled,String reason,long failedAt){
        if(generation!=ticket)return;
        var pending=recovery;
        String choice=connectedChoice;
        close();
        status.setText(reason);
        if(source==TalkHold.Input.TID&&pending==null)ui.inspectAudio();
        if(enabled||pending!=null){
            needsRetest=true;
            String device=switch(source){case TID->"TID-MIC";case AINA->"AINA";default->"Controller";};
            if(enabled)ui.event(device+" PTT unavailable · Test before use",true);
            if(choice!=null&&ble(choice)&&choice.equals(devices.getSelectedItem())){
                if(pending==null)pending=new Recovery(choice);
                schedule(pending,failedAt);
            }
            ui.desk.refresh();
        }
    }
    private void schedule(Recovery pending,long failedAt){
        pending.subscribed=false;pending.ignoreHeld=false;
        recovery=pending;connectedChoice=pending.choice;
        downs=ups=0;count.setText("Presses 0     Releases 0");
        int delay=pending.nextDelay();
        if(delay==0){
            pending.exhaustedAt=failedAt;
            status.setText("PTT unavailable · Choose Connect & test");
            // The foreground event may have reached Swing before this
            // disconnect. Use the helper's failure time for the cooldown.
            if(returnedAt>=0)foreground(returnedAt);
            if(pending.exhaustedAt>=0)ui.event("Bluetooth PTT unavailable · Connect and test again",false);
            return;
        }
        scheduleAttempt(pending,delay);
    }
    private void scheduleAttempt(Recovery pending,int delay){
        status.setText(delay==0?"Reconnecting PTT…":"PTT unavailable · Retrying in "+delay/1000+" s");
        int ticket=generation;
        pending.timer=new javax.swing.Timer(delay,e->{
            if(ticket!=generation||pending!=recovery||pending.timer!=e.getSource())return;
            pending.timer=null;
            if(!pending.choice.equals(devices.getSelectedItem())){close();return;}
            status.setText("Reconnecting PTT…");
            startHelper(pending.choice);
        });
        pending.timer.setRepeats(false);pending.timer.start();
    }
    void subscribed(int ticket){
        if(ticket!=generation||recovery==null||child==null)return;
        recovery.subscribed=true;
        if(source==TalkHold.Input.TID)ui.inspectAudio();
        ui.event("Bluetooth PTT reconnected · Retest before use",false);
        ui.desk.refresh();
    }
    void interruptPress(){
        var s=owner;if(s!=null)s.hold.cancel(source);
        var current=ui.session;if(current!=null)current.hold.cancelTail(source);
        release();
    }
    void release(){
        var s=owner;owner=null;if(s!=null)s.hold.release(source);
        if(ui.audioTests.accessoryHeld)ui.audioTests.release();
    }
    void open(){
        if(!onPage())return;
        if(devices.getSelectedItem()==null){find();return;}
        close();downs=ups=0;count.setText("Presses 0     Releases 0");
        String choice=(String)devices.getSelectedItem();
        source=controller(choice)?TalkHold.Input.CONTROLLER:choice.startsWith("A ")?TalkHold.Input.AINA:TalkHold.Input.TID;
        connectedChoice=choice;
        status.setText("Connecting…");audioCheck();
        startHelper(choice);
    }
    private void startHelper(String choice){
        int ticket=generation;
        if(!launchSlots.tryAcquire()){
            disconnected(ticket,false,"PTT helper busy · Try again shortly");
            return;
        }
        var launch=helperLauncher;
        opening=new javax.swing.Timer(10_000,e->{
            if(ticket==generation&&opening==e.getSource())
                disconnected(ticket,false,"PTT helper timed out · Try again");
        });
        opening.setRepeats(false);opening.start();
        Thread.ofPlatform().daemon().name("Conduit PTT startup").start(()->{
            try{
                if(ticket!=generation)return;
                var proc=launch.start(choice);
                if(ticket!=generation){retire(proc);return;}
                SwingUtilities.invokeLater(()->{
                    if(ticket!=generation||!choice.equals(devices.getSelectedItem())){
                        Thread.ofVirtual().start(()->retire(proc));return;
                    }
                    opening.stop();opening=null;
                    child=proc;
                    if(source==TalkHold.Input.TID&&recovery==null)ui.inspectAudio();
                    Thread.ofPlatform().daemon().start(()->listen(proc,ticket,choice.startsWith("T "),hid(choice)));
                });
            }catch(IOException|RuntimeException failed){
                long failedAt=Master.now();
                SwingUtilities.invokeLater(()->disconnected(ticket,false,"PTT helper unavailable · Try again",failedAt));
            }finally{launchSlots.release();}
        });
    }
    static final class Reports {
        final BleMask mask=new BleMask();
        boolean initialized;
        long lastPulse=-1;
        private long lastStamp,lastEdge,lastNeutral=Long.MIN_VALUE;
        private boolean waitForNeutral;
        BleMask.Edge notification(String line,long stamp,long at,long arrival)throws IOException{
            // A neutral report cannot start or extend a hold. Use receipt time
            // for its timeout check so wall clock jitter cannot invert a tap.
            // Out-of-order source reports during a hold still cancel it.
            // GATT callbacks may enter the helper in a different order from
            // their source timestamps. A delayed down after an all-up must
            // never start another hold or move the newest timestamp back.
            if(stamp<lastStamp)return mask.held?mask.reset():BleMask.Edge.NONE;
            boolean neutral=line.equals("KEY 0")||!mask.tid&&line.equals("KEY 128");
            if(neutral){
                if(mask.held)at=arrival;
                lastNeutral=stamp;
                waitForNeutral=false;
            }else if(initialized&&(line.equals("KEY 1")||!mask.tid&&line.equals("KEY 129"))&&
                    (stamp==lastNeutral||waitForNeutral)){
                // Windows rounds GATT timestamps to milliseconds in our pipe.
                // Release wins a tie. A repeated down or alternating AINA
                // heartbeat cannot establish the start of another gesture.
                lastStamp=stamp;
                waitForNeutral=true;
                return mask.reset();
            }
            if(at==lastEdge-1)at=lastEdge;
            lastStamp=stamp;
            lastEdge=at;
            return accept(line,at);
        }
        void check(long now)throws IOException{
            if(lastPulse>=0&&(now<lastPulse||now-lastPulse>=1000))
                throw new IOException("Bluetooth helper stalled · Test again");
            if(mask.expired(now))throw new IOException("Button timeout · Connect and test again");
        }
        void pulse(long stamp,long wall,long now)throws IOException{
            check(now);
            long delay=wall-stamp;
            if(lastPulse<0||stamp<=0||delay<0||delay>=1000)
                throw new IOException("Invalid Bluetooth heartbeat · Test again");
            lastPulse=now-delay;
        }
        Reports(boolean tid){initialized=mask.tid=tid;}
        static long eventTime(long stamp)throws IOException{
            return eventTime(stamp,Master::now,System::currentTimeMillis);
        }
        static long eventTime(long stamp,java.util.function.LongSupplier uptime,
                              java.util.function.LongSupplier wall)throws IOException{
            // A scheduling pause between reading uptime and computing the age
            // can backdate a release past its press. Sample both in one tick.
            for(int i=0;i<4;i++){
                long at=uptime.getAsLong(),now=wall.getAsLong();
                if(at==uptime.getAsLong())return at-age(stamp,now);
            }
            throw new IOException("Button timing unavailable · Test again");
        }
        static long age(long stamp,long now)throws IOException{
            long delay=now-stamp;
            if(stamp<=0||delay<0||delay>300)throw new IOException("Delayed button report · Test again");
            return delay;
        }
        BleMask.Edge accept(String line,long now)throws IOException{
            int at=line.indexOf(' ');
            if(at<0)throw new IOException("Invalid button message");
            int raw=Integer.parseInt(line.substring(at+1));
            if(raw<0||raw>255||mask.tid&&raw>1)throw new IOException("Invalid button state");
            byte[] bytes={(byte)raw};
            if(!initialized&&line.startsWith("BEFORE "))mask.beforeRead(bytes);
            else if(!initialized&&line.startsWith("INITIAL ")){mask.initial(bytes);initialized=true;}
            else if(initialized&&line.startsWith("KEY "))return mask.report(bytes,now);
            else throw new IOException("Unexpected button state");
            return BleMask.Edge.NONE;
        }
    }
    void listen(Process proc,int ticket,boolean tid){
        listen(proc,ticket,tid,false);
    }
    // A native pipe read can stall even after a readiness check. Keep reads
    // off the watchdog thread and bound both the backlog and each report.
    static final class ButtonPipe implements Runnable {
        final InputStream input;
        final java.util.concurrent.ArrayBlockingQueue<String> lines=new java.util.concurrent.ArrayBlockingQueue<>(32);
        volatile boolean finished;
        ButtonPipe(InputStream input){this.input=input;}
        public void run(){
            byte[] bytes=new byte[1024];
            byte[] pending=new byte[512];
            int length=0;
            try{
                for(int n;(n=input.read(bytes))>=0;){
                    for(int i=0;i<n;i++){
                        if(Thread.currentThread().isInterrupted())return;
                        if(bytes[i]=='\n'){
                            lines.put(new String(pending,0,length,java.nio.charset.StandardCharsets.UTF_8).stripTrailing());
                            length=0;
                        }else{
                            if(length>=pending.length)return;
                            pending[length++]=bytes[i];
                        }
                    }
                }
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
            catch(IOException disconnected){/* The monitor releases PTT on end of input. */}
            finally{finished=true;}
        }
    }
    void listen(Process proc,int ticket,boolean tid,boolean hid){
        var reports=new Reports(tid);
        var controller=source==TalkHold.Input.CONTROLLER?new ControllerButton():null;
        long opened=Master.now(),subscribedAt=0;
        boolean subscribed=false,tidHeldAtSetup=false;
        String result=controller==null?"Button disconnected":"Controller unavailable · Connect and test again";
        InputStream input=null;
        Thread reader=null;
        try{
            input=proc.getInputStream();
            var pipe=new ButtonPipe(input);
            reader=Thread.ofPlatform().daemon().name("Conduit button pipe").start(pipe);
            while(ticket==generation&&proc.isAlive()){
                if(pipe.finished&&pipe.lines.isEmpty())break;
                String line=pipe.lines.poll(20,java.util.concurrent.TimeUnit.MILLISECONDS);
                if(ticket!=generation||!proc.isAlive())break;
                if(controller!=null)controller.check(Master.now());
                reports.check(Master.now());
                if(!subscribed&&Master.now()-opened>=20000)throw new IOException("Button setup timed out");
                if(line==null)continue;
                if(controller!=null){
                    String[] fields=line.split(" ");
                    if(fields.length!=3||!fields[0].equals(hid?"HID":"BUTTON"))throw new IOException("Invalid controller report");
                    // Arrival order uses one monotonic clock. Subtracting wall-clock
                    // age from successive reads can reverse adjacent events by 1 ms.
                    long arrival=Master.now();
                    long at=Reports.eventTime(Long.parseLong(fields[2]));
                    int key=Integer.parseInt(fields[1]);
                    var edge=hid?controller.hid(key,arrival):controller.sample(key,arrival);
                    if(!subscribed){subscribed=true;report(ticket,"Release all buttons, then tap your PTT");}
                    if(edge==BleMask.Edge.LOST)throw new IOException("Button conflict · Test again");
                    if(edge==BleMask.Edge.PRESS||edge==BleMask.Edge.RELEASE){
                        synchronized(this){
                            if(generation!=ticket)return;
                            controllerKey=controller.number;
                            event(ticket,edge==BleMask.Edge.PRESS,at>enabledAt,at);
                        }
                    }
                    continue;
                }
                if(line.startsWith("ERROR ")){result=line.substring(6);break;}
                if(line.startsWith("READY ")){
                    if(subscribed)throw new IOException("Unexpected button restart");
                    String[] fields=line.split(" ");
                    if(fields.length!=3)throw new IOException("Invalid Bluetooth setup · Test again");
                    boolean matches=tid?fields[1].equals("FFE1")||fields[1].equals("FF01"):fields[1].equals("BEEF");
                    if(!matches||!reports.initialized)throw new IOException("Unexpected Bluetooth service · Test again");
                    subscribedAt=Long.parseLong(fields[2]);
                    reports.lastPulse=Reports.eventTime(subscribedAt);
                    subscribed=true;
                    if(recovery!=null)SwingUtilities.invokeLater(()->subscribed(ticket));
                    report(ticket,!tid?"Release all buttons, then tap PTT1":
                        tidHeldAtSetup?"Release PTT, then tap and release once":"Connected • tap and release once");
                    continue;
                }
                if(line.startsWith("ALIVE ")){
                    reports.pulse(Long.parseLong(line.substring(6)),System.currentTimeMillis(),Master.now());
                    continue;
                }
                long at=Master.now(),stamp=0;
                if(line.startsWith("KEY ")||line.startsWith("BEFORE ")){
                    int split=line.lastIndexOf(' ');
                    stamp=Long.parseLong(line.substring(split+1));
                    at=Reports.eventTime(stamp);
                    line=line.substring(0,split);
                }
                var edge=stamp==0?reports.accept(line,at):reports.notification(line,stamp,at,Master.now());
                if(edge==BleMask.Edge.LOST)throw new IOException("Button interrupted · Connect and test again");
                // TID training also consumes raw reports, even for Edge.NONE.
                if(reports.waitForNeutral||stamp!=0&&stamp<reports.lastStamp)continue;
                // Windows can deliver notifications while the subscription write
                // is pending. Observe state but never train on those events.
                // TID reports raw edges, so suppress repeats until all-up too.
                if(!subscribed||tidHeldAtSetup||!physical&&stamp<=subscribedAt){
                    if(tid)tidHeldAtSetup=line.equals("KEY 1");
                    continue;
                }
                // TID sends no initial state. Count its first test tap without keying.
                if(tid)event(ticket,line.equals("KEY 1"),edge==BleMask.Edge.PRESS&&at>enabledAt,at);
                else if(edge==BleMask.Edge.PRESS||edge==BleMask.Edge.RELEASE)
                    event(ticket,edge==BleMask.Edge.PRESS,at>enabledAt,at);
            }
        }catch(Exception e){result=Session.message(e);}
        finally{
            // Release the radio before cleanup. Process termination can block
            // or fail even when the helper has stopped sending reports.
            synchronized(this){
                if(ticket==generation){
                    boolean enabled=!testing;
                    physical=false;testing=true;interruptPress();
                    if(child==proc)child=null;
                    String reason=result;
                    long failedAt=Master.now();
                    SwingUtilities.invokeLater(()->disconnected(ticket,enabled,reason,failedAt));
                }
            }
            // Closing the pipe is also process cleanup. A try-with-resources
            // around the loop would close it before interruptPress above.
            if(reader!=null)reader.interrupt();
            try{retire(proc);}
            finally{if(input!=null)try{input.close();}catch(IOException ignored){}}
        }
    }
    void event(int ticket,boolean down,boolean allowed){
        event(ticket,down,allowed,Master.now());
    }
    synchronized void event(int ticket,boolean down,boolean allowed,long at){
        if(ticket!=generation)return;
        var pending=recovery;
        if(pending!=null&&testing){
            // A hold begun off-page, including repeats after returning to
            // settings, cannot qualify the replacement subscription.
            if(pending.ignoreHeld||at<=testSince){
                pending.ignoreHeld=down;
                return;
            }
        }
        if(physical==down)return;
        physical=down;
        long edge=++edgeNumber;
        if(down)downs++;else{ups++;release();ready=true;}
        var s=ui.session;
        if(down&&s!=null)s.hold.cancelTail(source);
        Object press=down&&allowed&&!testing&&s!=null?s.elapsedPressTicket(at):null;
        SwingUtilities.invokeLater(()->{
            if(ticket!=generation)return;
            if(down&&allowed&&press==null&&!testing&&!onPage()&&Master.now()-at<=300)
                ui.requestRouteCheck(s);
            if(edge!=edgeNumber)return;
            count.setText((controllerKey==0?"":"Button "+controllerKey+"    ·    ")+"Presses "+downs+"     Releases "+ups);
            use.setEnabled(ready&&!physical);
            status.setText(physical?"PTT pressed":testing?"Test passed • enable button when ready":"PTT ready");
            if(ui.audioTests.visibleTest()){
                if(s==null&&ui.session==null&&ui.isActive()&&down&&allowed&&!testing&&physical&&
                        at>ui.desk.testPageSince&&Master.now()-at<=300&&!ui.audioTests.capturing){
                    ui.audioTests.start();ui.audioTests.accessoryHeld=ui.audioTests.capturing;
                    if(!physical||ticket!=generation)release();
                }
                return;
            }
            if(press==null||s!=ui.session||testing||onPage()||!physical||s.link.listenOnly||
                Master.now()-at>300||ui.desk.muted||!s.acceptsPress(press))return;
            owner=s;ui.replayAudio.stop();
            s.talk(source,press,()->owner==s&&ticket==generation&&!testing&&physical&&edge==edgeNumber);
            if(ticket!=generation||testing)interruptPress();
            else if(!physical||edge!=edgeNumber)release();
        });
    }
}
