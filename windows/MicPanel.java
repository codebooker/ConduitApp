package local.relay.voice;

import java.awt.*;
import javax.swing.*;
import static local.relay.voice.Conduit.*;

// Swing owns the draft. The audio worker only sees immutable snapshots.
final class MicPanel extends JPanel {
    final AudioTests test;
    final JComboBox<?>[] centers=new JComboBox<?>[3];
    final JSlider[] bands=new JSlider[3];
    final JLabel advice=label("",14,MINT);
    final JCheckBox trial=new JCheckBox("Preview gain");
    final JButton flat=button("Reset EQ",()->setBands(0));
    final JButton save=button("Save EQ only",this::saveEQ);
    final JButton apply=button("Apply to all",this::applyAll);
    MicCalibration reading;
    boolean loading,applied;
    volatile int revision;
    MicPanel(AudioTests test){
        super(new BorderLayout(8,6));
        this.test=test;
        setOpaque(false);
        var strip=Skin.clear(new GridLayout(1,3,12,0));
        String[] names={"Low","Mid","High"};
        for(int i=0;i<3;i++){
            var cell=Skin.clear(new BorderLayout());
            String name=names[i];
            var value=label(name+"   0 dB",14,Skin.WHITE);
            var slider=bands[i]=new JSlider(-6,6,0);
            slider.setMinorTickSpacing(1);slider.setMajorTickSpacing(6);
            slider.setPaintTicks(true);slider.setSnapToTicks(true);
            slider.setPreferredSize(new Dimension(130,32));
            slider.getAccessibleContext().setAccessibleName(name);
            slider.addChangeListener(e->{
                value.setText(name+"   "+TransmitGain.labelDb(slider.getValue()));
                if(!loading&&!slider.getValueIsAdjusting())changed();
            });
            var center=new JComboBox<String>();
            centers[i]=center;
            for(int n=0;n<=SpeechEQ.LAST[i];n++)center.addItem(SpeechEQ.label(i,n));
            center.setSelectedIndex(SpeechEQ.DEFAULT[i]);
            center.getAccessibleContext().setAccessibleName(name+" frequency");
            center.addActionListener(e->{if(!loading)changed();});
            var header=Skin.clear(new BorderLayout(4,0));
            header.add(value);header.add(center,BorderLayout.EAST);
            cell.add(header,BorderLayout.NORTH);cell.add(slider);strip.add(cell);
        }
        add(strip);
        var top=Skin.clear(new BorderLayout(12,0));
        top.add(label("Transmit EQ",16,Skin.WHITE),BorderLayout.WEST);top.add(advice);
        add(top,BorderLayout.NORTH);
        var actions=Skin.clear(new GridLayout(1,4,8,0));
        trial.addActionListener(e->{test.stop();test.refresh();});
        for(var c:new JComponent[]{flat,save,trial,apply}){
            if(c instanceof JButton b)b.setMargin(new Insets(4,3,4,3));
            actions.add(c);
        }
        apply.setToolTipText("Save EQ and set the suggested gain for all nine transmit modes");
        apply.getAccessibleContext().setAccessibleName("Apply EQ and gain to all modes");
        add(actions,BorderLayout.SOUTH);
        load();
    }
    int saved(){return test.app.prefs.getInt(MicCalibration.EQ,0)&SpeechEQ.SETTINGS;}
    int profile(){
        int value=0;
        for(int i=0;i<3;i++){
            value|=(bands[i].getValue()&15)<<(4*i);
            value=SpeechEQ.withIndex(value,i,centers[i].getSelectedIndex());
        }
        return value;
    }
    void load(){setBands(saved());}
    void setBands(int value){
        loading=true;
        for(int i=0;i<3;i++){
            centers[i].setSelectedIndex(SpeechEQ.index(value,i));
            int n=(value>>(i*4))&15;
            bands[i].setValue(n>7?n-16:n);
        }
        loading=false;
        if(test.eq!=null)changed();
    }
    void resetReading(){revision++;reading=null;trial.setSelected(false);applied=false;}
    void changed(){
        resetReading();
        test.stop();
        short[] raw=test.sample;
        if(raw==null)return;
        int ticket=revision,p=profile();
        test.worker.execute(()->{
            var result=MicCalibration.measure(raw,p,()->ticket==revision);
            SwingUtilities.invokeLater(()->{
                if(ticket!=revision||test.sample!=raw)return;
                reading=result;test.refresh();
            });
        });
    }
    boolean validReading(){return reading!=null&&reading.db!=MicCalibration.NONE;}
    int gain(TransmitGain.Mode mode){
        return trial.isSelected()&&validReading()?reading.db:mode.read(test.app.prefs);
    }
    int previewProfile(int db){
        return profile()|((trial.isSelected()&&validReading())?4096:MicCalibration.profile(test.app.prefs,db)&4096);
    }
    boolean editable(){return test.app.session==null&&!test.capturing;}
    void saveEQ(){
        if(!editable())return;
        test.app.prefs.putInt(MicCalibration.EQ,profile());
        trial.setSelected(false);test.stop();test.state.setText("EQ saved");
    }
    void applyAll(){
        if(!editable()||!validReading()||test.sample==null)return;
        var app=test.app;
        app.prefs.putInt(MicCalibration.EQ,profile());
        app.prefs.putInt(MicCalibration.AUTO,reading.db);
        for(var mode:TransmitGain.Mode.values()){
            app.prefs.putInt(mode.key(),reading.db);
            app.transmitGain.controls.get(mode).setSelectedIndex((reading.db+24)/3);
        }
        app.transmitGain.refresh();
        trial.setSelected(false);applied=true;test.calibrating=false;
        if(app.desk.settings.stage==3){app.desk.settings.calibrationDone=true;app.desk.settings.next.setText("Next");}
        test.stop();
    }
    void update(){
        boolean edit=editable();
        for(var b:bands)b.setEnabled(edit);
        for(var center:centers)center.setEnabled(edit);
        flat.setEnabled(edit&&profile()!=0);
        save.setEnabled(edit&&profile()!=saved());
        trial.setEnabled(edit&&validReading()&&!applied);
        apply.setEnabled(edit&&validReading()&&!applied);
        advice.setText(test.sample==null?
            (test.calibrating?"Speak for 5 s. Release to set all modes near −15 dBFS.":
            "Speak for 5 s, adjust EQ, then select a mode."):
            reading==null?"Measuring…":!validReading()?reading.result:
            (applied?"Saved for all modes   ":"Suggested   ")+reading.result);
    }
}
