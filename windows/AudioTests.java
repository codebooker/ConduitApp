package local.relay.voice;

import java.awt.*;
import java.awt.event.*;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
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
        if(!current.getAsBoolean())return null;
        if(version==Version.ORIGINAL)return sample;
        try(var trim=new TransmitGain.Trim(db)){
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
    final TestCapture capture;
    final JLabel state=label("Ready to record",16,WHITE),detail=label("",14,MUTED);
    final JLabel duration=label("",14,MINT),tip=label("",14,MUTED);
    final JProgressBar progress=new JProgressBar(0,1000);
    final JButton record=new JButton("Hold Space to record"),stop=button("Stop playback",this::stop);
    final JButton returnLink;
    final JButton clearSample=button("Clear sample",this::clearSample);
    final JButton[] choices=new JButton[Version.values().length];
    final JCheckBox lighter=new JCheckBox("Lighter M17 playback");
    final ExecutorService worker=Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("Offline audio").factory());
    Version selected=Version.ORIGINAL,reference=Version.BM;
    volatile int generation;
    volatile boolean held;
    volatile int position,total;
    Replay.Preview preview;
    LiveOutput.Factory output;
    volatile boolean accessoryHeld;
    boolean capturing,processing;
    short[] sample;
    final javax.swing.Timer meter=new javax.swing.Timer(60,e->tick());
    AudioTests(Conduit app){
        super(new BorderLayout(0,8));this.app=app;capture=new TestCapture(app);output=app::output;
        setBorder(BorderFactory.createEmptyBorder(4,8,6,8));
        returnLink=link("‹  Back to radio",()->{
            if(app.desk.settings.stage>0)app.desk.settings.select("Sound");else app.desk.showPage(0);
        });
        var middle=Skin.clear(new BorderLayout(16,0));
        var left=card(10,true);left.setPreferredSize(new Dimension(265,100));
        var info=Skin.clear(new GridLayout(0,1,0,3));
        info.add(state);info.add(detail);info.add(duration);
        var track=Skin.clear(new BorderLayout());progress.setPreferredSize(new Dimension(100,8));
        progress.setForeground(MINT);progress.setBackground(EDGE);track.add(progress,BorderLayout.CENTER);
        track.setBorder(BorderFactory.createEmptyBorder(8,0,8,0));info.add(track);
        left.add(info);
        var controls=Skin.clear(new GridLayout(0,1,0,5));
        record.setBackground(MINT);record.setForeground(NAVY);record.setFont(new Font("Segoe UI",Font.BOLD,15));
        record.setPreferredSize(new Dimension(100,39));record.setMargin(new Insets(4,4,4,4));
        record.addMouseListener(new MouseAdapter(){
            public void mousePressed(MouseEvent e){if(SwingUtilities.isLeftMouseButton(e)&&app.desk.currentTestPress(e.getWhen()))start();}
            public void mouseReleased(MouseEvent e){release();}
            public void mouseExited(MouseEvent e){release();}
        });
        controls.add(record);controls.add(stop);controls.add(clearSample);
        left.add(controls,BorderLayout.SOUTH);middle.add(left,BorderLayout.WEST);
        var right=Skin.clear(new BorderLayout(0,9));
        var grid=Skin.clear(new GridLayout(4,3,8,8));
        for(var v:Version.values()){
            var b=choices[v.ordinal()]=Skin.action(v.title,()->choose(v));
            b.setMargin(new Insets(4,2,4,2));grid.add(b);
        }
        right.add(grid);right.add(tip,BorderLayout.SOUTH);
        middle.add(right);add(middle);
        var footer=Skin.clear(new BorderLayout(8,5));
        lighter.addActionListener(e->{if(selected.m17()&&sample!=null)choose(selected);});
        footer.add(lighter,BorderLayout.WEST);
        footer.add(returnLink);
        footer.add(link("Transmit gain  ›",app.transmitGain::open),BorderLayout.EAST);
        footer.add(label("Up to 15 seconds  ·  Nothing is transmitted or saved to disk.",14,MUTED),BorderLayout.SOUTH);
        add(footer,BorderLayout.SOUTH);
        refresh();
    }
    boolean visibleTest(){return app.desk!=null&&app.desk.page==3&&app.desk.settings.getSelectedComponent()==this;}
    void enter(){
        returnLink.setVisible(app.desk.settings.stage==0);
        if(sample==null){
            for(var v:Version.values())if(v.mode==app.transmitGain.current()){reference=v;break;}
        }
        state.setText(app.session!=null?"Radio connected":sample==null?"Ready to record":"Ready to compare");
        refresh();
    }
    String formatName(){
        return switch(selected){
            case ORIGINAL->"Original mic audio";
            case FILTERED->reference.title+" input";
            case DIRECT,ASL->"G.711 µ-law";
            case GSM->"GSM";
            case PROJECT25->"IMBE";
            case HIGH,LOW->lighter.isSelected()?"Codec2 · Lighter":"Codec2";
            case STAR->"Rust Star";
            case NX,BM,YSF->"Rust 583";
        };
    }
    String name(){return selected.title+(selected.m17()&&lighter.isSelected()?" · Lighter":"");}
    void refresh(){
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
            formatName()+"  ·  "+TransmitGain.labelDb(reference.mode.read(app.prefs)));
        tip.setText(sample==null?"Hold Space on Record. Only you hear this.":"Select a version to replay from the start.");
        if(!processing&&!capturing){
            progress.setValue(0);
            duration.setText(sample==null?"15 s maximum":String.format(Locale.ROOT,"%.1f s  ·  %s",sample.length/16000.0,name()));
        }
    }
    void tick(){
        if(preview!=null)position=preview.position;
        int n=position,max=Math.max(1,total);
        progress.setValue((int)Math.min(1000,1000L*n/max));
        duration.setText(String.format(Locale.ROOT,"%.1f / %.1f s",n/1000.0,max/1000.0));
    }
    void cancel(){
        capture.cancel();generation++;held=false;capturing=processing=false;meter.stop();
        preview=null;app.replayAudio.stopPreview();state.setToolTipText(null);
        accessoryHeld=false;
    }
    void stop(){
        cancel();state.setText(sample==null?"Ready to record":"Ready to compare");refresh();
    }
    void clearSample(){
        sample=null;stop();
    }
    void leave(){
        clearSample();selected=Version.ORIGINAL;lighter.setSelected(false);
    }
    void release(){held=false;accessoryHeld=false;}
    void start(){
        if(!visibleTest()||capturing||app.session!=null)return;
        if(app.desk.check.busy){state.setText("Finish mic test first");return;}
        if(app.desk.muted){state.setText("Unmute on Home");return;}
        app.replayAudio.stop();cancel();
        final int ticket=generation;
        sample=null;held=capturing=true;position=0;total=15000;
        state.setText("Recording…");refresh();tick();meter.start();
        capture.start(()->ticket==generation&&held,(frame,ms)->position=ms,raw->raw,raw->{
            if(ticket!=generation||!visibleTest())return;
            if(raw.length==0){fail(ticket,"Hold Space longer");return;}
            held=capturing=false;sample=raw;choose(selected);
        },message->fail(ticket,message));
    }
    void fail(int ticket,String message){
        SwingUtilities.invokeLater(()->{if(ticket==generation){stop();state.setText(message);}});
    }
    void choose(Version v){
        if(capturing||app.session!=null||!visibleTest())return;
        cancel();selected=v;
        if(v.mode!=null)reference=v;
        refresh();if(sample==null)return;
        if(app.desk.muted){state.setText("Unmute on Home");return;}
        int ticket=generation,db=reference.mode.read(app.prefs);
        boolean light=lighter.isSelected();Version mode=reference;short[] raw=sample;
        processing=true;position=0;total=raw.length/16;tick();state.setText("Preparing "+v.title);
        refresh();meter.start();
        worker.execute(()->{
            try{
                var audio=render(raw,v,mode,db,light,()->ticket==generation);
                if(ticket!=generation)return;
                if(audio==null||audio.length==0){fail(ticket,"No audio returned");return;}
                var format=v==Version.ORIGINAL?Session.IN:Session.OUT;
                SwingUtilities.invokeLater(()->{
                    if(ticket!=generation)return;
                    if(!visibleTest()||app.session!=null){stop();return;}
                    total=audio.length*1000/(int)format.getSampleRate();
                    preview=new Replay.Preview(format,()->state.setText("Playing "+v.title),error->{
                        if(ticket!=generation)return;
                        stop();
                        if(error!=null){
                            state.setText(error.split(" · ",2)[0]);
                            state.setToolTipText(error);
                        }
                    });
                    app.replayAudio.preview(audio,output,preview);
                });
            }catch(Exception|LinkageError ex){fail(ticket,"Audio test failed");}
        });
    }
}
