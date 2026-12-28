package local.relay.voice;

import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.swing.*;

final class Accessory extends JPanel {
    final Conduit ui;
    // Keep the helper command out of both Swing rendering and accessibility.
    static final class Choice {
        final String name;
        final UUID id;
        int number;
        Choice(String name,UUID id){this.name=name;this.id=id;}
        public String toString(){return number==0?name:name+" · Button "+number;}
        String command(){return "T "+name+" "+id;}
    }
    final JComboBox<Choice> devices=new JComboBox<>();
    private Choice connected;
    private Process scanner;
    private static final java.util.regex.Pattern DEVICE=java.util.regex.Pattern.compile(
        "T (TID-MIC[0-9A-F]{6}) ([0-9A-F]{8}-(?:[0-9A-F]{4}-){3}[0-9A-F]{12})",
        java.util.regex.Pattern.CASE_INSENSITIVE);
    final JLabel status=new JLabel("Pair audio in Bluetooth settings first, then find the PTT button.");
    final JLabel audioStatus=new JLabel("Select the microphone and speaker separately under Sound.");
    final JLabel count=new JLabel("Presses 0     Releases 0");
    final JButton use=new JButton("Enable button");
    volatile boolean testing=true,physical;
    volatile Session owner;
    volatile Process child;
    volatile int generation;
    volatile long edge,enabledAt;
    // Match Button.swift even across sleep and wall-clock corrections.
    static native long helperMillis();
    static long elapsed(){return Master.now()+Session.sleepMillis();}
    volatile boolean ready;
    int downs,ups;
    Accessory(Conduit ui){
        super(new BorderLayout());this.ui=ui;
        var box=Conduit.panel(18);
        var list=new JPanel(new GridLayout(0,1,0,10));
        list.add(Conduit.label("TID-MIC Bluetooth PTT",19,Skin.WHITE));
        devices.getAccessibleContext().setAccessibleName("Bluetooth PTT button");
        devices.setToolTipText("Choose the PTT button here. Select sound devices under Sound.");
        var row=new JPanel(new BorderLayout(10,0));row.add(devices);row.add(Conduit.button("Find devices",this::find),BorderLayout.EAST);list.add(row);
        var actions=new JPanel(new GridLayout(1,0,8,0));
        actions.add(Conduit.button("Connect & test",this::open));actions.add(use);actions.add(Conduit.button("Disconnect",this::close));list.add(actions);
        list.add(status);list.add(count);list.add(audioStatus);
        devices.addActionListener(e->{
            if(connected!=null&&connected!=selected())close();
            audioCheck();
        });
        list.add(new JLabel("Tap and release once here to test. This page never transmits."));
        list.add(new JLabel("The PTT button uses Bluetooth LE. Audio pairs separately in macOS."));
        use.setEnabled(false);
        use.addActionListener(e->{
            if(!onPage()||connected==null||connected!=selected()||!ready||physical||child==null||!child.isAlive())return;
            enabledAt=elapsed();testing=false;devices.setEnabled(false);status.setText("Enabled • ready when connected");ui.desk.showPage(0);
        });
        box.add(list,BorderLayout.CENTER);add(box);
    }
    void audioCheck(){
        if(devices.getSelectedItem()==null)return;
        String regex="(?i).*TID[- ]?MIC.*";
        var actual=ui.detected;
        if(actual==null){audioStatus.setText("Check audio devices under Sound.");return;}
        boolean in=actual.microphones().stream().anyMatch(name->name.matches(regex));
        boolean out=actual.speakers().stream().anyMatch(name->name.matches(regex));
        audioStatus.setText("Matching Mac audio devices    •    Mic "+(in?"found":"not found")+"    /    Speaker "+(out?"found":"not found"));
    }
    boolean onPage(){return ui.desk!=null&&ui.desk.page==3&&ui.desk.settings.getSelectedComponent()==this;}
    Process launch(String command)throws IOException{
        var args=new ArrayList<String>();
        args.add(Path.of(System.getProperty("java.library.path"),"Bluetooth","ConduitBluetooth").toString());
        args.addAll(Arrays.asList(command.split(" ")));
        return new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }
    Choice selected(){
        int i=devices.getSelectedIndex();
        return i<0?null:devices.getItemAt(i);
    }
    void discovered(int ticket,String value){
        if(ticket!=generation||!onPage())return;
        var match=DEVICE.matcher(value);
        if(!match.matches())return;
        var next=new Choice(match.group(1),UUID.fromString(match.group(2)));
        int count=0;
        for(int i=0;i<devices.getItemCount();i++){
            var other=devices.getItemAt(i);
            if(other.id.equals(next.id))return;
            if(other.name.equalsIgnoreCase(next.name))count++;
        }
        if(count>0){
            for(int i=0;i<devices.getItemCount();i++){
                var other=devices.getItemAt(i);
                if(other.name.equalsIgnoreCase(next.name)&&other.number==0)other.number=1;
            }
            next.number=count+1;
            if(selected()!=null&&selected().name.equalsIgnoreCase(next.name))devices.setSelectedIndex(-1);
            devices.setPrototypeDisplayValue(next);
        }
        devices.addItem(next);
    }
    void leavePicker(){
        // A verified, enabled button stays subscribed while browsing.
        if(testing){close();devices.removeAllItems();}
    }
    void find(){
        if(!onPage())return;
        close();devices.removeAllItems();devices.setPrototypeDisplayValue(null);
        int ticket=generation;
        status.setText("Looking for nearby TID-MIC devices…");
        Thread.ofVirtual().start(()->{
            try{
                var p=launch("scan");
                SwingUtilities.invokeLater(()->{
                    if(ticket==generation&&onPage())scanner=p;
                    else p.destroyForcibly();
                });
                try(var r=p.inputReader()){
                    for(String line;(line=r.readLine())!=null;){
                        String value=line;
                        SwingUtilities.invokeLater(()->discovered(ticket,value));
                    }
                }finally{p.destroyForcibly();}
                SwingUtilities.invokeLater(()->{
                    if(ticket!=generation||!onPage())return;
                    scanner=null;
                    boolean duplicate=false;
                    for(int i=0;i<devices.getItemCount();i++)duplicate|=devices.getItemAt(i).number>0;
                    status.setText(devices.getItemCount()==0?"No compatible button found":duplicate?
                        "Numbers apply to this scan. Wake only your mic and scan again if unsure.":
                        "Select your accessory and choose Connect & test");
                });
            }catch(Exception e){report(ticket,Session.message(e));}
        });
    }
    void report(int ticket,String text){SwingUtilities.invokeLater(()->{if(generation==ticket)status.setText(text);});}
    private static void retire(Process proc){
        if(proc!=null)Thread.ofPlatform().daemon().start(()->proc.destroyForcibly());
    }
    void close(){
        // Retire the old reader and its counters as one operation. A late
        // release from that helper must never pass the next button's test.
        synchronized(this){
            ++generation;testing=true;ready=false;physical=false;lost();
            downs=ups=0;
        }
        count.setText("Presses 0     Releases 0");
        devices.setEnabled(true);
        connected=null;
        Process oldScanner=scanner,oldButton=child;
        scanner=null;child=null;
        retire(oldScanner);retire(oldButton);
        use.setEnabled(false);status.setText("Disconnected");
    }
    void lost(){
        var current=ui.session;
        if(current!=null)current.hold.cancelTail(TalkHold.Input.TID);
        var s=owner;owner=null;if(s!=null)s.hold.cancel(TalkHold.Input.TID);
        if(ui.audioTests.accessoryHeld)ui.audioTests.release();
    }
    void release(){
        var s=owner;owner=null;if(s!=null)s.hold.release(TalkHold.Input.TID);
        if(ui.audioTests.accessoryHeld)ui.audioTests.release();
    }
    void open(){
        if(!onPage())return;
        var choice=selected();
        if(choice==null){
            if(devices.getItemCount()==0)find();
            else status.setText("Choose a button to test");
            return;
        }
        close();
        int ticket=generation;

        try{
            beginTest(ticket,choice,launch(choice.command()));
        }catch(IOException e){ui.error(e);}
    }
    void beginTest(int ticket,Choice choice,Process proc){
        if(ticket!=generation||!onPage()||choice!=selected()||child!=null){
            retire(proc);
            return;
        }
        child=proc;
        connected=choice;
        status.setText("Connecting…");
        audioCheck();
        Thread.ofPlatform().daemon().start(()->listen(proc,ticket));
    }
    // A native read can hang after available() reports data. Only the
    // monitor handles button state, deadlines and the active generation.
    static final class ButtonPipe implements Runnable {
        final InputStream source;
        final java.util.concurrent.ArrayBlockingQueue<ByteArrayInputStream> chunks=
            new java.util.concurrent.ArrayBlockingQueue<>(8);
        static final ByteArrayInputStream END=new ByteArrayInputStream(new byte[0]);
        volatile boolean finished;
        ButtonPipe(InputStream source){this.source=source;}
        public void run(){
            try{
                while(!Thread.currentThread().isInterrupted()){
                    byte[] block=new byte[256];
                    int n=source.read(block);
                    if(n<=0)break;
                    chunks.put(new ByteArrayInputStream(block,0,n));
                }
            }catch(InterruptedException stopped){Thread.currentThread().interrupt();}
            catch(IOException lost){/* The monitor cancels the hold at EOF. */}
            finally{
                finished=true;
                chunks.offer(END); // Wake a waiting monitor. A full queue already has work.
            }
        }
    }
    void listen(Process proc,int ticket){
        var reports=new ButtonReports(elapsed());
        var sink=new ButtonReports.Sink(){
            public void connected(){report(ticket,"Connected • tap and release once");}
            public void key(boolean down,boolean allowed,long at){event(ticket,down,allowed&&at>enabledAt,at);}
        };
        String result="Button disconnected";
        InputStream r=null;
        Thread reader=null;
        try{
            r=proc.getInputStream();
            var pipe=new ButtonPipe(r);
            reader=Thread.ofPlatform().daemon().name("Conduit button pipe").start(pipe);
            while(ticket==generation&&proc.isAlive()){
                long wait=reports.check(elapsed());
                if(pipe.finished&&pipe.chunks.isEmpty())break;
                // A pulse arrives every 150 ms. No idle polling between pulses.
                var chunk=pipe.chunks.poll(Math.min(1000,wait),java.util.concurrent.TimeUnit.MILLISECONDS);
                if(chunk==ButtonPipe.END||ticket!=generation||!proc.isAlive())break;
                if(chunk==null)continue;
                while(ticket==generation&&chunk.available()>0){
                    reports.poll(chunk,Accessory::elapsed,Accessory::helperMillis,sink);
                }
            }
        }catch(Exception e){result=Session.message(e);}
        finally{
            // A pipe close may wait for the helper. Revoke its hold first.
            disconnected(ticket,result);
            if(reader!=null)reader.interrupt();
            try{proc.destroyForcibly();}
            finally{if(r!=null)try{r.close();}catch(IOException ignored){}}
        }
    }
    void event(int ticket,boolean down,boolean allowed){event(ticket,down,allowed,elapsed());}
    synchronized void disconnected(int ticket,String reason){
        if(ticket!=generation)return;
        int retired=++generation;
        child=null;physical=false;testing=true;ready=false;lost();
        SwingUtilities.invokeLater(()->{if(generation==retired){close();status.setText(reason);}});
    }
    synchronized void event(int ticket,boolean down,boolean allowed,long at){
        if(ticket!=generation||physical==down)return;
        long press=++edge;
        physical=down;
        if(down)downs++;else{ups++;release();ready=true;}
        var s=ui.session;
        if(down&&s!=null)s.hold.cancelTail(TalkHold.Input.TID);
        long context=ui.testTransitions;
        long route=s==null?0:s.pressGeneration();
        boolean eligible=down&&allowed&&!testing&&s!=null&&s.acceptsEdge(route,at);
        SwingUtilities.invokeLater(()->{
            if(ticket!=generation||press!=edge)return;
            count.setText("Presses "+downs+"     Releases "+ups);
            use.setEnabled(ready&&!physical);
            status.setText(physical?"PTT pressed":testing?"Test passed • enable button when ready":"PTT ready");
            if(context!=ui.testTransitions)return;
            if(ui.audioTests.visibleTest()){
                if(s==null&&ui.session==null&&ui.isActive()&&down&&allowed&&!testing&&physical&&ui.buttonAge(at)>=0&&!ui.audioTests.capturing){
                    ui.audioTests.start();ui.audioTests.accessoryHeld=ui.audioTests.capturing;
                    if(!physical||ticket!=generation)release();
                }
                return;
            }
            if(!eligible||s!=ui.session||testing||onPage()||!physical||s.listen||s.link.listenOnly||s.transmitting||
                elapsed()-at>300||ui.desk.muted||!s.acceptsEdge(route,at))return;
            owner=s;ui.replayAudio.stop();s.talk(TalkHold.Input.TID,
                ()->s.acceptsEdge(route,at)&&owner==s&&ticket==generation&&!testing&&physical&&press==edge&&elapsed()-at<=300);
            if(!physical||ticket!=generation)release();
        });
    }
}
