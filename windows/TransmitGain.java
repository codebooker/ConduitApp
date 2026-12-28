package local.relay.voice;

import java.awt.*;
import java.util.*;
import java.util.prefs.Preferences;
import javax.swing.*;
import static local.relay.voice.Conduit.*;

final class TransmitGain extends JPanel {
    enum Mode {
        DMR("DMR",3), DSTAR("D-STAR",2), FUSION("System Fusion",6),
        M17("M17",4), NXDN("NXDN",11), P25("P25",7),
        ALLSTAR("AllStarLink",10), IAX("IAX Direct",8), ECHO("EchoLink",9);
        final String title;
        final int preview;
        Mode(String title,int preview){this.title=title;this.preview=preview;}
        static Mode of(QuickTune.Mode mode){
            return switch(mode){
                case BRANDMEISTER,TGIF,FREE,SYSTEM_X,ADN->DMR;
                case DSTAR->DSTAR;
                case YSF->FUSION;
                case M17->M17;
                case NXDN->NXDN;
                case P25->P25;
                case ASL,NODE->ALLSTAR;
                case IAX->IAX;
                case ECHOLINK->ECHO;
            };
        }
        String key(){return "txGainDb."+name();}
        int read(Preferences prefs){
            int value=prefs.getInt(key(),100);
            if(valid(value))return value;
            // Migrate old network-specific selections without increasing a quieter setting.
            int old=100;
            for(var m:QuickTune.Mode.values())if(of(m)==this){
                int index=prefs.getInt("txGain."+m.ordinal(),0);
                if(index>=1&&index<=7)old=Math.min(old,-12+3*(index-1));
            }
            if(valid(old))return old;
            int fallback=prefs.getInt("trim",-12);
            return valid(fallback)?fallback:-12;
        }
    }
    static boolean valid(int db){return db>=-24&&db<=6&&db%3==0;}
    static String labelDb(int db){return (db>0?"+":"")+db+" dB";}
    private static native double swap(double linear);
    static final class Trim implements AutoCloseable {
        final double previous;
        Trim(int db){
            if(!valid(db))throw new IllegalArgumentException("Invalid transmit gain");
            previous=swap(Math.pow(10,db/20.0));
        }
        public void close(){swap(previous);}
    }
    static short[] preview(short[] raw,Mode mode,int db){
        return preview(raw,mode,db,0);
    }
    static short[] preview(short[] raw,Mode mode,int db,int profile){
        if(raw.length==0)return raw;
        try(var trim=new PcmFilter.Trim(db,profile)){return PcmFilter.preview(raw,mode.preview,()->true);}
    }

    final Conduit app;
    final EnumMap<Mode,JComboBox<String>> controls=new EnumMap<>(Mode.class);
    final EnumMap<Mode,JLabel> labels=new EnumMap<>(Mode.class);
    final JLabel active=label("",15,MINT);
    final JButton shortcut=button("",this::open);
    TransmitGain(Conduit app){
        super(new BorderLayout(0,14));this.app=app;
        setBorder(BorderFactory.createEmptyBorder(16,18,16,18));
        var header=Skin.clear(new BorderLayout(10,6));
        header.add(label("Transmit gain",21,Skin.WHITE),BorderLayout.WEST);
        header.add(active,BorderLayout.EAST);
        header.add(new JLabel("Changes apply on your next press. Speaker volume stays the same."),BorderLayout.SOUTH);
        add(header,BorderLayout.NORTH);
        var grid=Skin.clear(new GridLayout(3,3,10,10));
        for(var m:Mode.values()){
            var tile=Skin.card(10,false);
            var title=label(m.title,15,Skin.WHITE);labels.put(m,title);
            var box=new JComboBox<String>();controls.put(m,box);
            for(int db=-24;db<=6;db+=3)box.addItem(labelDb(db));
            box.setSelectedIndex((m.read(app.prefs)+24)/3);
            box.getAccessibleContext().setAccessibleName(m.title+" transmit gain");
            box.addActionListener(e->{
                app.prefs.putInt(m.key(),box.getSelectedIndex()*3-24);
                refresh();
            });
            tile.add(title,BorderLayout.NORTH);tile.add(box,BorderLayout.SOUTH);grid.add(tile);
        }
        add(grid);
        var footer=Skin.clear(new BorderLayout(12,6));
        footer.add(new JLabel("All DMR networks share one level. Hold Space on Home while offline to test."),BorderLayout.NORTH);
        footer.add(button("Set all to −12 dB or quieter",()->{
            for(var box:controls.values())if(box.getSelectedIndex()>4)box.setSelectedIndex(4);
        }),BorderLayout.WEST);
        footer.add(new JLabel("Quieter settings are preserved."),BorderLayout.CENTER);
        add(footer,BorderLayout.SOUTH);
        app.station.mode.addActionListener(e->SwingUtilities.invokeLater(this::refresh));
        refresh();
    }
    Mode current(){return Mode.of(app.station.current);}
    int gain(){return current().read(app.prefs);}
    void open(){app.desk.settings.setSelectedComponent(this);}
    void refresh(){
        Mode m=current();
        for(var entry:labels.entrySet())entry.getValue().setForeground(entry.getKey()==m?MINT:Skin.WHITE);
        String value=m.title+"  ·  "+labelDb(gain());
        active.setText("Selected  ·  "+value);
        shortcut.setText(value+"  ›");
    }
}
