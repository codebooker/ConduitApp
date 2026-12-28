package local.relay.voice;

import java.awt.*;
import java.awt.event.*;
import java.nio.*;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import javax.sound.sampled.*;
import javax.swing.*;
import static local.relay.voice.Conduit.*;
import static local.relay.voice.Skin.*;
import static local.relay.voice.TransmitGain.Mode.*;

final class AudioTests extends JPanel {
    enum Version {
        ORIGINAL("Original",null,0), FILTERED("Filtered",null,1), NX("NXDN",NXDN,11),
        STAR("D-STAR",DSTAR,2), BM("DMR",DMR,3), YSF("YSF DN",FUSION,6),
        HIGH("M17 3200",M17,4), LOW("M17 1600",M17,5), PROJECT25("P25",P25,7),
        DIRECT("IAX",IAX,8), ASL("AllStar",ALLSTAR,10), GSM("EchoLink",ECHO,9);
        final String title;
        final TransmitGain.Mode mode;
        final int choice;
        Version(String title,TransmitGain.Mode mode,int choice){this.title=title;this.mode=mode;this.choice=choice;}
        boolean m17(){return this==HIGH||this==LOW;}
    }
    static short[] render(short[] sample,Version version,Version reference,int db,boolean lighter,BooleanSupplier current){
        return render(sample,version,reference,db,lighter,current,0);
    }
    static short[] render(short[] sample,Version version,Version reference,int db,boolean lighter,BooleanSupplier current,int profile){
        if(!current.getAsBoolean())return null;
        if(version==Version.ORIGINAL)return sample;
        try(var trim=new PcmFilter.Trim(db,profile)){
            return switch(version){
                case FILTERED->PcmFilter.preview(sample,reference.choice,current);
                case STAR,BM->Main.render(sample,version.choice);
                case NX->YsfVoice.compareNxdn(sample,current);
                case YSF->YsfVoice.compare(sample,current);
                case HIGH,LOW->Codec2.compare(sample,version==Version.HIGH,current,lighter);
                case PROJECT25->Imbe.compare(sample,current);
                case GSM->GsmVoice.compare(sample,current);
                case DIRECT,ASL->PcmFilter.compare(sample,G711.ULAW,current);
                default->throw new IllegalArgumentException();
            };
        }
    }

    final Conduit app;
    final JLabel state=label("Ready to record",20,WHITE),detail=label("",14,MUTED);
    final JLabel duration=label("",14,MINT),tip=label("",14,MUTED);
    final JProgressBar progress=new JProgressBar(0,1000);
    final JButton record=new JButton("Hold Space to record"),stop=button("Stop playback",this::stop);
    final JButton clearSample=button("Clear sample",this::clearSample);
    final JButton[] choices=new JButton[Version.values().length];
    final JCheckBox lighter=new JCheckBox("Lighter M17 playback");
    final ExecutorService worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Offline audio").factory());
    Version selected=Version.ORIGINAL,reference=Version.BM;
    volatile int generation;
    volatile boolean held;
    volatile int position,total;
    volatile boolean accessoryHeld;
    boolean capturing,processing;
    short[] sample;
    final javax.swing.Timer meter=new javax.swing.Timer(60,e->tick());
    final JButton returnLink;
    final MicPanel eq;
    boolean calibrating;
    void beginCalibration(){clearSample();eq.load();calibrating=true;selected=Version.ORIGINAL;}
    void endCalibration(){calibrating=false;eq.update();}

    AudioTests(Conduit app){
        super(new BorderLayout(0,14));this.app=app;
        eq=new MicPanel(this);
        var content=new JPanel(new BorderLayout(0,10)){
            @Override public Dimension getPreferredSize(){
                var size=super.getPreferredSize();
                if(getParent() instanceof JViewport viewport&&viewport.getWidth()>0)
                    size.width=viewport.getWidth();
                return size;
            }
        };
        content.setOpaque(false);
        content.setBorder(BorderFactory.createEmptyBorder(8,12,8,12));
        returnLink=link("‹  Back to radio",()->app.desk.showPage(0));
        var middle=Skin.clear(new BorderLayout(16,0));
        var left=card(10,true);left.setPreferredSize(new Dimension(228,218));
        var info=Skin.clear(new GridLayout(0,1,0,3));
        info.add(state);info.add(detail);info.add(duration);
        var track=Skin.clear(new BorderLayout());progress.setPreferredSize(new Dimension(100,8));
        progress.setForeground(MINT);progress.setBackground(EDGE);track.add(progress,BorderLayout.CENTER);
        track.setBorder(BorderFactory.createEmptyBorder(8,0,8,0));info.add(track);
        left.add(info);
        var controls=Skin.clear(new BorderLayout(0,6));
        record.setBackground(MINT);record.setForeground(NAVY);record.setFont(new Font("Helvetica Neue",Font.BOLD,15));
        record.setPreferredSize(new Dimension(100,44));record.setMargin(new Insets(4,4,4,4));
        record.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e)&&app.currentLocalPress(e.getWhen()))start();}
            public void mouseReleased(MouseEvent e){release();}
            public void mouseExited(MouseEvent e){release();}
        });
        controls.add(record,BorderLayout.NORTH);
        var tools=Skin.clear(new GridLayout(1,2,5,0));
        stop.setText("Stop");clearSample.setText("Clear");
        tools.add(stop);tools.add(clearSample);controls.add(tools);
        left.add(controls,BorderLayout.SOUTH);middle.add(left,BorderLayout.WEST);
        var right=Skin.clear(new BorderLayout(0,9));
        var grid=Skin.clear(new GridLayout(4,3,8,8));
        for(var v:Version.values()){
            var b=choices[v.ordinal()]=Skin.action(v.title,()->choose(v));
            b.setMargin(new Insets(4,2,4,2));grid.add(b);
        }
        right.add(grid);right.add(tip,BorderLayout.SOUTH);
        middle.add(right);content.add(middle);
        var footer=Skin.clear(new BorderLayout(8,5));
        lighter.addActionListener(e->{if(selected.m17()&&sample!=null)choose(selected);});
        footer.add(lighter,BorderLayout.WEST);footer.add(returnLink);
        footer.add(link("Transmit gain  ›",app.transmitGain::open),BorderLayout.EAST);
        footer.add(label("Up to 15 seconds  ·  Nothing is transmitted or saved to disk.",14,MUTED),BorderLayout.SOUTH);
        footer.add(eq,BorderLayout.NORTH);
        content.add(footer,BorderLayout.SOUTH);
        var scroll=new JScrollPane(content);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);scroll.setBorder(null);scroll.getVerticalScrollBar().setUnitIncrement(18);
        add(scroll);
        refresh();
    }
    boolean visibleTest(){return app.desk!=null&&app.desk.page==3&&app.desk.settings.getSelectedComponent()==this;}
    void enter(){
        if(sample==null){
            for(var v:Version.values())if(v.mode==app.transmitGain.current()){reference=v;break;}
        }
        state.setText(app.session!=null?"Radio connected":sample==null?"Ready to record":"Ready to compare");
        refresh();
        // Space activates the focused button. Give Record focus after the card switch.
        if(visibleTest() && record.isEnabled())SwingUtilities.invokeLater(()->{
            if(visibleTest() && record.isEnabled() && record.isShowing())record.requestFocusInWindow();
        });
    }
    String formatName(){
        return switch(selected){
            case ORIGINAL->"Original mic audio";
            case FILTERED->reference.title+" input";
            case DIRECT,ASL->"G.711 µ-law";
            case GSM->"GSM";
            case PROJECT25->"IMBE";
            case HIGH,LOW->lighter.isSelected()?"Codec2 · Lighter":"Codec2";
            case STAR->"Conduit Rust · AMBE";
            case NX,BM,YSF->"Conduit Rust · AMBE+2";
        };
    }
    String name(){return selected.title+(selected.m17()&&lighter.isSelected()?" · Lighter":"");}
    void refresh(){
        eq.update();
        boolean offline=app.session==null;
        for(var v:Version.values()){
            var b=choices[v.ordinal()];b.setEnabled(offline&&!capturing);
            b.setBackground(v==selected?new Color(0x164b3d):new Color(0x0c202e));
            b.setForeground(v==selected?MINT:WHITE);
        }
        record.setEnabled(offline);record.setText(capturing?"Release to finish":"Hold Space to record");
        record.setBackground(capturing?new Color(0xffb65e):MINT);
        stop.setEnabled(processing);clearSample.setEnabled(sample!=null||capturing);
        lighter.setEnabled(offline&&!capturing);
        detail.setText(!offline?"Disconnect to run a test":selected==Version.ORIGINAL?formatName():
            formatName()+"  ·  "+TransmitGain.labelDb(eq.gain(reference.mode)));
        tip.setText(sample==null?"Hold the record button or use Space when focused.":"Select a version to replay from the start.");
        if(!processing&&!capturing){
            progress.setValue(0);
            duration.setText(sample==null?"15 s maximum":String.format(Locale.ROOT,"%.1f s  ·  %s",sample.length/16000.0,name()));
        }
    }
    void tick(){
        int n=position,max=Math.max(1,total);
        progress.setValue((int)Math.min(1000,1000L*n/max));
        duration.setText(String.format(Locale.ROOT,"%.1f / %.1f s",n/1000.0,max/1000.0));
    }
    void cancel(){
        generation++;held=false;capturing=processing=false;meter.stop();
        accessoryHeld=false;
    }
    void stop(){
        cancel();state.setText(sample==null?"Ready to record":"Ready to compare");refresh();
    }
    void clearSample(){
        sample=null;eq.resetReading();stop();
    }
    void leave(){
        calibrating=false;clearSample();eq.load();selected=Version.ORIGINAL;lighter.setSelected(false);
    }
    void release(){held=false;accessoryHeld=false;}
    void start(){
        if(!visibleTest()||capturing||app.session!=null)return;
        if(app.desk.check.busy){state.setText("Finish mic test first");return;}
        if(app.desk.muted){state.setText("Unmute on Home");return;}
        app.replayAudio.stop();cancel();
        final int ticket=generation;
        eq.resetReading();sample=null;held=capturing=true;position=0;total=15000;
        state.setText("Recording…");refresh();tick();meter.start();
        int profile=eq.profile();
        worker.execute(()->{
            try(var mic=app.input()){
                if(generation!=ticket||!held){fail(ticket,"Hold Space longer");return;}
                mic.open(Session.IN,3200);mic.start();
                byte[] bytes=new byte[480000];int n=0;
                while(generation==ticket&&held&&n<bytes.length){
                    int got=mic.read(bytes,n,Math.min(640,bytes.length-n));
                    if(got<=0)break;
                    n+=got;position=n/32;
                }
                if(ticket!=generation)return;
                if(n<640){fail(ticket,"Hold Space longer");return;}
                short[] raw=new short[n/2];ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(raw);
                mic.stop();
                var reading=MicCalibration.measure(raw,profile,()->generation==ticket);
                SwingUtilities.invokeLater(()->{
                    if(ticket!=generation||!visibleTest())return;
                    held=capturing=false;sample=raw;
                    eq.reading=reading;
                    if(calibrating&&reading.db!=MicCalibration.NONE&&app.session==null&&profile==eq.saved()){
                        eq.applyAll();calibrating=false;
                    }
                    choose(selected);
                });
            }catch(Exception ex){fail(ticket,"Check microphone");}
        });
    }
    void fail(int ticket,String message){
        SwingUtilities.invokeLater(()->{if(ticket==generation){stop();state.setText(message);}});
    }
    void choose(Version v){
        if(capturing||app.session!=null||!visibleTest())return;
        app.replayAudio.stop();cancel();selected=v;
        if(v.mode!=null)reference=v;
        refresh();if(sample==null)return;
        if(app.desk.muted){state.setText("Unmute on Home");return;}
        int ticket=generation,db=eq.gain(reference.mode),profile=eq.previewProfile(db);
        boolean light=lighter.isSelected();Version mode=reference;short[] raw=sample;
        processing=true;position=0;total=raw.length/16;tick();state.setText("Preparing "+v.title);
        refresh();meter.start();
        worker.execute(()->{
            try{
                var audio=render(raw,v,mode,db,light,()->ticket==generation,profile);
                if(ticket!=generation)return;
                if(audio==null||audio.length==0){fail(ticket,"No audio returned");return;}
                var format=v==Version.ORIGINAL?Session.IN:Session.OUT;
                try(var out=app.output()){
                    out.open(format,(int)format.getSampleRate()/5);
                    if(ticket!=generation)return;
                    byte[] pcm=app.voiceOutput(audio);
                    int step=(int)format.getSampleRate()/25;
                    total=audio.length*1000/(int)format.getSampleRate();
                    out.start();
                    SwingUtilities.invokeLater(()->{if(ticket==generation)state.setText("Playing "+v.title);});
                    for(int i=0;i<pcm.length&&ticket==generation;){
                        int space=out.available()&~1;
                        if(space==0){Thread.sleep(5);continue;}
                        int n=out.write(pcm,i,Math.min(space,Math.min(step,pcm.length-i)));
                        if(n<=0)break;
                        i+=n;position=(int)(out.getMicrosecondPosition()/1000);
                    }
                    if(ticket==generation)out.drain();
                    out.stop();out.flush();
                }
                SwingUtilities.invokeLater(()->{if(ticket==generation)stop();});
            }catch(Exception|LinkageError ex){fail(ticket,"Audio test failed");}
        });
    }
}
