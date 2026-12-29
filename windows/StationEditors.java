package local.relay.voice;

import java.awt.*;
import javax.swing.*;
import static local.relay.voice.QuickTune.Mode.*;
import static local.relay.voice.Conduit.*;
import static local.relay.voice.Skin.*;

// Edit drafts separately from the Home station. Opening a settings page must not retune it.
final class StationEditors {
    static final String IDENTITY="Call sign & radio IDs";
    final SettingsIndex settings;
    final Station station;
    final JTextField call=new JTextField(),dmr=new JTextField(),p25=new JTextField(),nx=new JTextField();
    final JTextField node=new JTextField(),server=new JTextField(),user=new JTextField(),
        extension=new JTextField(),context=new JTextField();
    final JPasswordField password=new JPasswordField();
    final JLabel operator=new JLabel();
    final JScrollPane identity,iax;

    StationEditors(SettingsIndex settings){
        this.settings=settings;
        station=settings.ui.station;
        watch(station.call,()->password.setText(""));
        identity=editor(new String[]{"Call sign","DMR ID","P25 radio ID","NXDN ID"},
            new JComponent[]{call,dmr,p25,nx},
            "Leave P25 blank to use your DMR ID. Leave NXDN blank to listen only.",
            "Save station",this::saveIdentity);
        iax=editor(new String[]{"Call sign","Node number","Server / port","Username","Extension","Context","Password"},
            new JComponent[]{operator,node,server,user,extension,context,password},
            "Enter the node operator’s login. Saving replaces this station’s IAX login. Voice is unencrypted.",
            "Save login",this::saveIax);
        for(var field:new JTextField[]{server,user,node,extension,context})watch(field,()->password.setText(""));
    }
    JScrollPane editor(String[] captions,JComponent[] fields,String hint,String action,Runnable save){
        var content=clear(new BorderLayout(0,16));
        content.setBorder(BorderFactory.createEmptyBorder(16,16,16,16));
        var entries=clear(new GridLayout(0,1,0,8));
        for(int i=0;i<fields.length;i++){
            var line=clear(new BorderLayout(12,0));
            var caption=label(captions[i],15,WHITE);
            caption.setLabelFor(fields[i]);caption.setPreferredSize(new Dimension(145,36));
            line.add(caption,BorderLayout.WEST);line.add(fields[i]);entries.add(line);
        }
        var footer=clear(new BorderLayout(0,12));
        footer.add(label("<html><body style='width:320px'>"+hint+"</body></html>",14,MUTED));
        footer.add(button(action,save),BorderLayout.SOUTH);
        content.add(entries,BorderLayout.NORTH);content.add(footer);
        return SettingsIndex.soundScroll(content);
    }
    String read(QuickTune.Mode mode,String key,JTextField field,String fallback){
        return station.current==mode?field.getText():station.prefs.node(mode.name()).get(key,fallback);
    }
    boolean offline(){
        if(settings.ui.session==null&&station.call.isEnabled())return true;
        settings.ui.error(new IllegalStateException("Disconnect before editing your station."));
        return false;
    }
    void open(boolean login){
        if(!offline())return;
        String mine=Contacts.upper(station.call);
        if(login){
            if(!Contact.valid(mine)){settings.ui.error(new IllegalArgumentException("Set your call sign first."));return;}
            operator.setText(mine);
            node.setText(read(IAX,"target",station.target,""));
            server.setText(read(IAX,"host",station.host,""));
            user.setText(read(IAX,"user",station.user,""));
            extension.setText(read(IAX,"extension",station.extension,"s"));
            context.setText(read(IAX,"context",station.context,"radio-secure"));
            password.setText("");
            settings.select(IAX.label);
        }else{
            call.setText(mine);
            dmr.setText(read(BRANDMEISTER,"id",station.id,""));
            p25.setText(read(P25,"id",station.id,""));
            nx.setText(read(NXDN,"id",station.id,""));
            settings.select(IDENTITY);
        }
    }
    void setId(QuickTune.Mode mode,String value){
        station.prefs.node(mode.name()).put("id",value);
        if(station.current==mode&&!station.id.getText().equals(value)){
            station.secret.setText("");
            station.id.setText(value);
        }
    }
    void saveIdentity(){
        if(!offline())return;
        String mine=Contacts.upper(call),bm=dmr.getText().trim(),p=p25.getText().trim(),n=nx.getText().trim();
        if(!Contact.valid(mine)||mine.length()>8||(!bm.isEmpty()&&!bm.matches("[1-9][0-9]{6}"))||(!p.isEmpty()&&!p.matches("[1-9][0-9]{6}"))
            ||!Station.validNxdn(n)){
            settings.ui.error(new IllegalArgumentException("Check your call sign, seven-digit DMR and P25 IDs, and optional NXDN ID (1–65534)."));
            return;
        }
        if(!mine.equals(Contacts.upper(station.call))){station.secret.setText("");station.proxySecret.setText("");}
        station.call.setText(mine);station.prefs.put("call",mine);
        setId(BRANDMEISTER,bm);setId(P25,p.isEmpty()?bm:p);setId(NXDN,n);
        // Match device sync: seed empty DMR profiles without replacing network-specific IDs.
        for(var mode:QuickTune.Mode.values()){
            if(mode.network!=null&&!bm.isEmpty()&&read(mode,"id",station.id,"").isBlank())setId(mode,bm);
        }
        settings.select("Settings");
    }
    void saveIax(){
        if(!offline())return;
        try{
            if(!operator.getText().equals(Contacts.upper(station.call)))throw new IllegalStateException("Reopen IAX Direct for this station.");
            var draft=new Station(IAX);
            draft.call.setText(operator.getText());draft.target.setText(node.getText().trim());
            draft.host.setText(server.getText().trim());draft.user.setText(user.getText().trim());
            draft.extension.setText(extension.getText().trim());draft.context.setText(context.getText().trim());
            new IaxNode(draft.destination(),draft.host.getText(),draft.user.getText(),draft.extension.getText(),draft.context.getText());
            char[] chars=password.getPassword();
            try{
                if(chars.length==0)throw new IllegalArgumentException("Enter the node password.");
                draft.protectLogin(new String(chars));
                draft.save(false);
            }finally{java.util.Arrays.fill(chars,(char)0);password.setText("");}
            if(station.current==IAX){
                station.secret.setText("");station.host.setText(draft.host.getText());station.user.setText(draft.user.getText());
                station.extension.setText(draft.extension.getText());station.context.setText(draft.context.getText());station.loginHint();
            }
            settings.select("Settings");
        }catch(Exception e){settings.ui.error(e);}
    }
}
