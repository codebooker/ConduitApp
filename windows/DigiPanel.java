package local.relay.voice;

import java.awt.*;
import java.util.*;
import javax.swing.*;
import org.json.JSONObject;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.BarcodeFormat;
import static local.relay.voice.Conduit.button;

final class DigiPanel {
    final Logbooks b;
    java.util.function.Function<String,DigiQsl.Transport> transport=DigiQsl::live;
    void showSettings(){
        b.app.desk.settings.select("Logbooks");
        SwingUtilities.invokeLater(()->{
            connect.scrollRectToVisible(new Rectangle(0,0,connect.getWidth(),connect.getHeight()));
            if(connect.isEnabled())connect.requestFocusInWindow();
        });
    }
    final JCheckBox log=new JCheckBox("Log to DigiQSL on Home"), cards=new JCheckBox("Automatically send a QSL card");
    final JButton connect,forget;
    final Set<String> pending=new HashSet<>();
    final JComboBox<String> report=new JComboBox<>(DigiQsl.reports());
    boolean updatingReport;
    boolean checking;
    DigiPanel(Logbooks b,JPanel rows){
        this.b=b;
        rows.add(Conduit.label("DigiQSL",18,Conduit.MINT));
        var line=new JPanel(new GridLayout(1,3,8,0));rows.add(line);
        line.add(connect=button("Check token",this::setup));
        line.add(button("Mobile QR code",()->prompt(true)));
        line.add(forget=button("Disconnect",()->{
            if(b.confirm("Remove the DigiQSL token for "+b.call+"?")){
                disconnect();
            }
        }));
        var switches=new JPanel(new GridLayout(1,2));switches.add(log);switches.add(cards);rows.add(switches);
        rows.add(new JLabel("Premium or Founder required. Save a design with your own photo first."));
        var rs=new JPanel(new GridLayout(1,2));
        rs.add(new JLabel("DigiQSL default RS sent"));rs.add(report);rows.add(rs);
        report.addActionListener(e->{
            if(!updatingReport&&linked())b.prefs.put("digiRS",report.getSelectedIndex()>0?(String)report.getSelectedItem():"");
        });
        log.addActionListener(e->{disable();b.prefs.putBoolean("digi",log.isSelected());changed();});
        cards.addActionListener(e->{
            b.prefs.putBoolean("cards",cards.isSelected()&&b.confirm("Request a card for each new Home log using your default DigiQSL design?"));
            changed();
        });
    }
    void disconnect(){disable();b.prefs.remove("digiRS");Vault.forget(slot());changed();b.status.setText("DigiQSL disconnected. Local contacts are unchanged.");}
    void disable(){b.prefs.putBoolean("cards",false);b.prefs.putBoolean("digi",false);}
    void changed(){b.reload();b.app.desk.refresh();}
    String slot(){return "digi."+b.call;}
    boolean linked(){return b.prefs!=null&&Vault.has(slot());}
    boolean active(){return linked()&&b.prefs.getBoolean("digi",false);}
    void reload(){
        connect.setEnabled(b.prefs!=null&&!checking);forget.setEnabled(linked()&&!checking);
        connect.setText(checking?"Checking…":linked()?"Replace token":"Check token");
        updatingReport=true;
        report.setEnabled(linked());
        String rs=linked()?b.prefs.get("digiRS",DigiQsl.DEFAULT_RS):"";
        report.setSelectedItem(rs.isEmpty()?"Leave blank":rs);
        updatingReport=false;
        log.setEnabled(linked());log.setSelected(active());
        cards.setEnabled(active());cards.setSelected(active()&&b.prefs.getBoolean("cards",false));
    }
    String prompt(boolean qr){
        var field=new JPasswordField(30);
        int answer=JOptionPane.showConfirmDialog(b.app,new Object[]{qr?"Paste token to display privately for 60 seconds":"Paste personal API token for "+b.call,field},"DigiQSL",JOptionPane.OK_CANCEL_OPTION);
        char[] chars=field.getPassword();
        String key=new String(chars).trim();Arrays.fill(chars,(char)0);field.setText("");
        if(answer!=0)return "";
        if(!DigiQsl.valid(key)){JOptionPane.showMessageDialog(b.app,"Check the DigiQSL token.");return "";}
        if(qr)try{
            var bits=new QRCodeWriter().encode(DigiQsl.PREFIX+key,BarcodeFormat.QR_CODE,390,390);
            var image=new java.awt.image.BufferedImage(390,390,1);
            for(int y=0;y<390;y++)for(int x=0;x<390;x++)image.setRGB(x,y,bits.get(x,y)?0:0xffffff);
            var dialog=new JOptionPane(new JLabel(new ImageIcon(image)),JOptionPane.PLAIN_MESSAGE).createDialog(b.app,"Private DigiQSL token • Scan in Conduit");
            var timer=new javax.swing.Timer(60000,e->dialog.dispose());timer.setRepeats(false);timer.start();
            try{dialog.setVisible(true);}finally{timer.stop();dialog.dispose();image.flush();}
        }catch(Exception ex){JOptionPane.showMessageDialog(b.app,"Could not create QR code.");}
        return qr?"":key;
    }
    void setup(){
        String call=b.call,key=prompt(false),slot=slot();
        if(key.isEmpty()||!call.equals(b.call))return;
        checkToken(call,key,slot);
    }
    void checkToken(String call,String key,String slot){
        if(checking||!DigiQsl.valid(key)||!call.equals(b.call)||!slot.equals(slot()))return;
        checking=true;reload();
        DigiQsl.worker.execute(()->{
            try{
                DigiQsl.check(transport.apply(key),call);
                SwingUtilities.invokeLater(()->{
                    checking=false;
                    if(call.equals(b.call))try{
                        Vault.save(slot,key);disable();b.status.setText("Connected to DigiQSL. Choose your logging options.");
                    }catch(Exception e){b.status.setText("Could not save token securely.");}
                    changed();
                });
            }catch(Exception e){SwingUtilities.invokeLater(()->{checking=false;reload();if(call.equals(b.call))b.status.setText(DigiQsl.error(e));});}
        });
    }
    String key(JSONObject row){return DigiQsl.receipt(row);}
    String state(JSONObject row){return b.prefs==null||!b.call.equals(row.optString("mine"))?"—":pending.contains(key(row))?"Checking…":b.prefs.get(key(row),"—");}
    void logged(JSONObject row){
        if(active()&&row.optBoolean("saved")&&!row.optBoolean("imported")&&!row.optBoolean("fromWRL")&&b.call.equals(row.optString("mine"))&&state(row).equals("—"))upload(row,cards.isSelected(),"",true);
    }
    void manual(JSONObject row){
        if(!linked()||!b.call.equals(row.optString("mine"))){JOptionPane.showMessageDialog(b.app,"Connect DigiQSL for this station in Logbooks.");return;}
        String id=b.prefs.get("s"+key(row),"");
        if(!id.isEmpty()){upload(row,false,id,false);return;}
        String call=b.call,original=key(row);
        String[] bands=DigiQsl.bands();
        var picker=new JComboBox<>(Arrays.stream(bands).map(Bands::label).toArray(String[]::new));
        picker.setSelectedIndex(-1);
        boolean missing=DigiQsl.needsBand(row);
        String title=row.optString("peer")+" • "+state(row);
        Object message=missing?new Object[]{title,"Choose a band for this contact only",picker,
            "For internet contacts this is a placeholder. The band is saved on submission."}:title+"\nCheck any uncertain uploads before retrying.";
        int choice=JOptionPane.showOptionDialog(b.app,message,"DigiQSL",0,-1,null,new String[]{"Log only","Log and request card","Cancel"},"Cancel");
        submitChoice(row,call,original,choice,missing?picker.getSelectedIndex():-1);
    }
    void submitChoice(JSONObject row,String call,String original,int choice,int selected){
        if(choice!=0&&choice!=1)return;
        int index=b.book.list.indexOf(row);
        if(index<0||!call.equals(b.call)||!linked()||!original.equals(key(row))||b.uploading.contains(row.optString("id"))||b.running!=null){
            JOptionPane.showMessageDialog(b.app,"Contact changed or busy. Reopen it and try again.");return;
        }
        if(DigiQsl.needsBand(row)){
            if(selected<0){JOptionPane.showMessageDialog(b.app,"Choose a band before submitting.");return;}
            try{
                var updated=DigiQsl.withBand(row,DigiQsl.bands()[selected]);
                DigiQsl.record(updated,call);
                b.book.persist(updated);b.book.list.set(index,updated);b.book.refresh();
                upload(updated,choice==1,"",false);
            }catch(Exception e){JOptionPane.showMessageDialog(b.app,"Could not save the band. Check this contact.");}
        }else upload(row,choice==1,"",false);
    }
    void upload(JSONObject row,boolean card,String id,boolean auto){
        var prefs=b.prefs;String k=key(row),slot=slot(),call=b.call;
        if(!pending.add(k))return;
        try{
            String adif=id.isEmpty()?DigiQsl.withReport(DigiQsl.record(row,call),prefs.get("digiRS",DigiQsl.DEFAULT_RS)):"";
            if(id.isEmpty())prefs.put(k,"Check DigiQSL before retrying");
            b.book.refresh();
            DigiQsl.worker.execute(()->{
                try{
                    if(auto&&(!prefs.getBoolean("digi",false)||card&&!prefs.getBoolean("cards",false)))throw new DigiQsl.Problem("Cancelled");
                    var t=transport.apply(Vault.get(slot));
                    var result=id.isEmpty()?DigiQsl.submit(t,adif,card):DigiQsl.refresh(t,id);
                    prefs.put("s"+k,result.id);prefs.put(k,result.label);
                }catch(Exception e){
                    if(id.isEmpty())prefs.put(k,DigiQsl.error(e));
                    else {SwingUtilities.invokeLater(()->{pending.remove(k);if(call.equals(b.call)){b.book.refresh();b.app.status(DigiQsl.error(e));}});return;}
                }
                SwingUtilities.invokeLater(()->{pending.remove(k);if(call.equals(b.call)){b.status.setText("DigiQSL · "+prefs.get(k,""));b.book.refresh();}});
            });
        }catch(Exception e){pending.remove(k);prefs.put(k,DigiQsl.error(e));b.book.refresh();}
    }
}
