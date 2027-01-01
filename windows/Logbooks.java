package local.relay.voice;

import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.prefs.Preferences;
import javax.swing.*;
import org.json.*;
import static local.relay.voice.Conduit.*;

final class Logbooks extends JPanel {
    final Conduit app;
    final Contacts book;
    final DigiPanel digi;
    final JLabel account=new JLabel(),qrz=new JLabel(),wrl=new JLabel(),status=new JLabel("Only manually logged contacts can be sent to QRZ.");
    final JCheckBox onLog=new JCheckBox("Send on Log caller"),auto=new JCheckBox("Sync new WRL contacts");
    final JCheckBox wrlHome=new JCheckBox("Send to WRL on Log caller");
    final JComboBox<String> band=new JComboBox<>(Bands.OPTIONS);
    final Set<String> uploading=new HashSet<>();
    final Set<String> homeQueue=new HashSet<>();
    interface QrzPost {String send(String token,String adif)throws Exception;}
    QrzPost post=Qrz::send;
    java.util.function.BiFunction<String,WrlApi.Transfer,WrlApi.Request> wrlRequest=Logbooks::request;
    String call="";
    Preferences prefs;
    WrlApi.Transfer running;
    boolean loading,again;
    record Book(String id,String name){public String toString(){return name;}}
    Logbooks(Conduit app){
        super(new BorderLayout(0,12));this.app=app;book=app.contacts;
        setBorder(BorderFactory.createEmptyBorder(16,18,16,18));
        var rows=new JPanel(new GridLayout(0,1,0,7));
        rows.add(account);
        rows.add(label("QRZ Logbook",18,MINT));
        var qr=new JPanel(new GridLayout(1,3,8,0));qr.add(qrz);
        qr.add(button("Check / save key",this::setupQrz));qr.add(button("Forget key",()->forget(false)));rows.add(qr);
        var bands=new JPanel(new GridLayout(1,3,8,0));bands.add(onLog);bands.add(new JLabel("Default contact band"));bands.add(band);rows.add(bands);
        rows.add(new JLabel("Only new saves from Home use this option. Changing the key or band turns it off."));
        rows.add(label("World Radio League",18,MINT));rows.add(wrl);
        var wr=new JPanel(new GridLayout(1,3,8,0));wr.add(button("Choose logbook",this::setupWrl));
        wr.add(button("Sync now",()->sync()));wr.add(button("Disconnect WRL",()->forget(true)));rows.add(wr);
        rows.add(wrlHome);
        var past=new JPanel(new GridLayout(1,2,8,0));past.add(auto);past.add(button("Review past contacts",this::past));rows.add(past);
        rows.add(new JLabel("WRL uses 70 cm / 440 MHz as placeholders for Conduit internet contacts."));
        digi=new DigiPanel(this,rows);
        var tools=new JPanel(new GridLayout(1,3,8,0));
        tools.add(button("Export logbook",book::export));tools.add(button("Device sync",()->DeviceSync.open(app)));
        tools.add(button("View contacts",()->{app.desk.showPage(2);app.tabs.setSelectedComponent(book);}));rows.add(tools);
        var wrap=new JPanel(new BorderLayout());wrap.add(rows,BorderLayout.NORTH);
        var scroll=new JScrollPane(wrap);scroll.setBorder(null);scroll.getVerticalScrollBar().setUnitIncrement(16);
        add(scroll);add(status,BorderLayout.SOUTH);status.setForeground(MINT);
        band.setRenderer(new DefaultListCellRenderer(){
            public Component getListCellRendererComponent(JList<?> list,Object v,int i,boolean sel,boolean focus){
                return super.getListCellRendererComponent(list,Bands.label((String)v),i,sel,focus);
            }
        });
        band.addActionListener(e->{if(!loading&&prefs!=null){prefs.put("band",(String)band.getSelectedItem());disableQrz();reload();}});
        onLog.addActionListener(e->{
            if(onLog.isSelected()&&!confirm("Send new contacts to QRZ when you press Log caller on Home?\n"+call+"  ·  "+Bands.label(defaultBand())+"\nCall signs, time, destination, mode and band will be shared."))onLog.setSelected(false);
            prefs.putBoolean("onLog",onLog.isSelected());app.desk.refresh();
        });
        wrlHome.addActionListener(e->{
            if(wrlHome.isSelected()&&!confirm("Send new internet contacts to WRL when you press Log caller for "+call+"?\nWRL uses 70 cm / 440 MHz as placeholders."))wrlHome.setSelected(false);
            prefs.putBoolean("wrlHome",wrlHome.isSelected());app.desk.refresh();
        });
        auto.addActionListener(e->{
            if(auto.isSelected()&&!confirm("Sync new internet contacts with WRL for "+call+"?\nConduit uses 70 cm / 440 MHz as placeholders. Existing contacts require separate review."))auto.setSelected(false);
            prefs.putBoolean("auto",auto.isSelected());reload();app.desk.refresh();if(auto.isSelected())sync();else stop();
        });
        watch(app.station.call,this::station);station();
        var timer=new javax.swing.Timer(900000,e->{if(auto.isSelected()&&app.isShowing())sync();});
        timer.setInitialDelay(10000);if(!Boolean.getBoolean("conduit.layoutTest"))Skin.whileDisplayable(app,timer);
    }
    boolean confirm(String message){return JOptionPane.showConfirmDialog(app,message,"Logbook",JOptionPane.YES_NO_OPTION)==0;}
    void station(){
        String next=Contacts.upper(app.station.call);
        if(!next.equals(call)){stop();call=next;status.setText("Check your station and logbook selections.");}
        prefs=Contact.valid(call)?app.prefs.node("books").node(call.replace('/','_')):null;
        reload();
    }
    String slot(boolean league){return (league?"wrl.":"qrz.")+call;}
    String defaultBand(){return prefs==null?"":prefs.get("band",Bands.DEFAULT);}
    String bookId(){return prefs==null?"":prefs.get("book","");}
    void disableQrz(){prefs.putBoolean("onLog",false);onLog.setSelected(false);}
    void reload(){
        digi.reload();
        loading=true;
        boolean valid=prefs!=null,q=valid&&Vault.has(slot(false)),w=valid&&Vault.has(slot(true))&&!bookId().isEmpty();
        account.setText(valid?"Station  ·  "+call:"Enter your call sign in Station first.");
        qrz.setText(q?"Key saved for "+call:"No key saved");
        band.setEnabled(valid);band.setSelectedItem(defaultBand());
        onLog.setEnabled(q&&!defaultBand().isEmpty());onLog.setSelected(onLog.isEnabled()&&prefs.getBoolean("onLog",false));
        wrl.setText(w?"Connected  ·  "+prefs.get("name","WRL"):"No logbook connected");
        boolean background=w&&prefs.getBoolean("auto",false);
        wrlHome.setEnabled(w&&!background);wrlHome.setSelected(w&&(background||prefs.getBoolean("wrlHome",false)));
        wrlHome.setToolTipText(background?"Included in Sync new WRL contacts":null);
        auto.setEnabled(w);auto.setSelected(w&&prefs.getBoolean("auto",false));loading=false;if(app.books!=null)book.refresh();
    }
    void stop(){if(running!=null)running.stop();running=null;again=false;homeQueue.clear();}
    void forget(boolean league){
        if(prefs==null||!confirm("Remove the saved "+(league?"WRL":"QRZ")+" key for "+call+" from this PC?"))return;
        if(league){stop();prefs.remove("book");prefs.remove("name");prefs.remove("auto");prefs.remove("wrlHome");}else disableQrz();
        Vault.forget(slot(league));reload();status.setText("Disconnected. Local contacts are unchanged.");
    }
    String ask(boolean league)throws Exception{
        if(prefs==null)throw new IOException("Enter your call sign in Station first.");
        var key=new JPasswordField(30);boolean saved=Vault.has(slot(league));
        Object[] fields={call+"  ·  "+(league?"World Radio League":"QRZ Logbook"),"API key"+(saved?"  ·  Leave blank to check the saved key":""),key,
            "Check access and save with Windows protection. No contacts will be sent."};
        if(JOptionPane.showConfirmDialog(app,fields,"Check access",JOptionPane.OK_CANCEL_OPTION)!=0)return null;
        String value=new String(key.getPassword()).trim();key.setText("");
        if(value.isEmpty()&&saved)return Vault.get(slot(league));
        if(value.isBlank()||value.length()>1200||!value.matches("[!-~]+"))throw new IOException("Check your API key.");
        return value;
    }
    void setupQrz(){
        try{
            String token=ask(false),station=call;if(token==null)return;status.setText("Checking QRZ access…");
            Thread.ofVirtual().start(()->{
                try{
                    var reply=Qrz.status(token);
                    SwingUtilities.invokeLater(()->{
                        if(!station.equals(call))return;
                        try{
                            if(reply.access){
                                if(!Vault.has(slot(false))||!token.equals(Vault.get(slot(false))))disableQrz();
                                Vault.save(slot(false),token);reload();
                            }
                            status.setText(reply.message);
                        }catch(Exception ex){app.error(ex);}
                    });
                }catch(Exception ex){SwingUtilities.invokeLater(()->status.setText("QRZ check failed. Check the key and network."));}
            });
        }catch(Exception e){app.error(e);}
    }
    static WrlApi.Request request(String token,WrlApi.Transfer job){
        return WrlApi.paced(job,(path,data)->WrlApi.send(token,path,data,job));
    }
    void setupWrl(){
        try{
            String token=ask(true);if(token==null)return;stop();var job=running=new WrlApi.Transfer();
            status.setText("Reading your WRL logbooks…");
            Thread.ofVirtual().start(()->{
                try{
                    var choices=new ArrayList<Book>();
                    WrlApi.pages(request(token,job),"logbooks?limit=100",o->{
                        if(!o.optBoolean("isLocked")){
                            String name=o.getString("name").replace('<',' ').replace('>',' ').strip();
                            choices.add(new Book(UUID.fromString(o.getString("id")).toString(),name.substring(0,Math.min(55,name.length()))));
                        }
                    });
                    SwingUtilities.invokeLater(()->{
                        if(job!=running)return;
                        try{
                            if(choices.isEmpty()){status.setText("Create an unlocked WRL logbook first.");return;}
                            var chosen=(Book)JOptionPane.showInputDialog(app,"Choose a WRL logbook for "+call,"World Radio League",JOptionPane.PLAIN_MESSAGE,null,choices.toArray(),choices.getFirst());
                            if(chosen==null||running!=job){status.setText("Selection canceled.");return;}
                            Vault.save(slot(true),token);prefs.put("book",chosen.id);prefs.put("name",chosen.name);
                            prefs.putBoolean("auto",false);prefs.remove("wrlHome");reload();status.setText("WRL connected. Sync now imports Conduit contacts.");
                        }catch(Exception e){app.error(e);}finally{if(job==running)running=null;}
                    });
                }catch(Exception e){failed(job,e);}
            });
        }catch(Exception e){app.error(e);}
    }
    void failed(WrlApi.Transfer job,Exception e){
        SwingUtilities.invokeLater(()->{if(job==running){
            running=null;again=false;status.setText(e instanceof WrlApi.Failure?e.getMessage():"WRL interrupted. Check access and retry sync.");
        }});
    }
    void past(){
        if(!auto.isEnabled()){app.error(new IOException("Choose a WRL logbook first."));return;}
        var rows=book.list.stream().filter(o->WrlContact.eligible(o,call)&&!o.optBoolean("imported")&&!o.optBoolean("fromWRL")&&!bookId().equals(o.optString("wrlSent"))).toList();
        if(rows.isEmpty()){status.setText("No past contacts waiting for review.");return;}
        var names=rows.stream().map(o->Contact.utc(o.optLong("time"),"yyyy-MM-dd HH:mm")+" UTC   "+o.optString("peer")+"   "+o.optString("target")).toArray(String[]::new);
        var list=new JList<>(names);list.setVisibleRowCount(9);
        if(JOptionPane.showConfirmDialog(app,new Object[]{"Select the contacts to check and send if missing.",new JScrollPane(list),"Internet contacts use 70 cm / 440 MHz placeholders."},"Review WRL contacts",JOptionPane.OK_CANCEL_OPTION)!=0)return;
        try{for(int i:list.getSelectedIndices())queue(rows.get(i));if(!list.isSelectionEmpty())sync();}catch(Exception e){app.error(e);}
    }
    void queue(JSONObject row)throws Exception{
        row.remove("wrlConflict");row.put("wrlQueue",bookId()).put("wrlKey",StationCopy.key(row));book.persist(row);book.refresh();
    }
    boolean quick(String peer){
        return onLog.isSelected()&&QrzDelivery.eligible(true,false,false,"enabled",call,call,peer,defaultBand());
    }
    void sendQrz(JSONObject row,boolean fromHome){
        String id=row.getString("id"),mine=row.getString("mine");
        if(row.optBoolean("sent")||row.optBoolean("qrzFound")||uploading.contains(id)){app.status("Already sent or pending");return;}
        if(!Qrz.hasBand(row.optString("band"))){app.error(new IOException("Choose a band before sending to QRZ."));return;}
        if(!mine.equals(call)||!Vault.has(slot(false))){app.error(new IOException("Set up QRZ for "+mine+" in Settings → Logbook → QRZ Logbook first."));return;}
        if(!fromHome&&!confirm("Send "+row.getString("peer")+" on "+row.getString("band")+" to QRZ for "+call+"?"+(row.has("qrzIssue")?"\nA previous attempt is uncertain. Check QRZ before retrying.":"")))return;
        try{
            String adif=Contact.adif(mine,row.getString("peer"),row.getString("target"),row.getLong("time"),row.getString("band"),row.optBoolean("radio"));
            String token=Vault.get(slot(false));
            row.put("qrzIssue",QrzDelivery.UNKNOWN);book.persist(row);
            uploading.add(id);book.refresh();app.status("Sending to QRZ…");
            Thread.ofVirtual().start(()->{
                String result;
                try{result=post.send(token,adif);}catch(Exception e){result=QrzDelivery.UNKNOWN;}
                String answer=result;
                SwingUtilities.invokeLater(()->{
                    uploading.remove(id);
                    if("OK".equals(answer)){
                        row.remove("qrzIssue");row.put("sent",true);
                        try{book.persist(row);book.refresh();app.status("Logged "+row.optString("peer")+" · QRZ sent");}
                        catch(Exception ex){app.error(new IOException(QrzDelivery.UNSAVED));}
                    }else{
                        status.setText("Check QRZ before retrying.");book.refresh();
                        var notice=new JTextArea(answer,5,38);notice.setEditable(false);notice.setLineWrap(true);notice.setWrapStyleWord(true);
                        JOptionPane.showMessageDialog(app,notice,"QRZ Logbook",JOptionPane.WARNING_MESSAGE);
                    }
                });
            });
        }catch(Exception ex){app.error(ex);}
    }
    void saved(JSONObject row,boolean fresh)throws Exception{
        if(fresh&&auto.isSelected()&&WrlContact.eligible(row,call)){queue(row);sync();}
    }
    boolean homeWrl(String peer){
        return wrlHome.isSelected()&&Contact.valid(peer)&&!peer.equals(call)&&app.session!=null
            &&!app.session.silent&&call.equals(app.session.link.call);
    }
    void homeSaved(JSONObject row)throws Exception{
        digi.logged(row);
        if(call.equals(row.optString("mine"))&&quick(row.optString("peer")))sendQrz(row,true);
        if(homeWrl(row.optString("peer"))&&WrlContact.eligible(row,call)){
            queue(row);homeQueue.add(row.getString("id"));
            app.status(uploading.contains(row.getString("id"))?"Saved locally - QRZ sending - WRL queued":"Saved locally - WRL queued");
            sync(!auto.isSelected());
        }
    }
    void sync(){
        sync(false);
    }
    void sync(boolean homeOnly){
        if(!auto.isEnabled()){status.setText("Choose a WRL logbook first.");return;}
        if(running!=null){again=true;return;}
        String station=call,id=bookId(),key=slot(true);
        var rows=new ArrayList<JSONObject>();
        for(var row:book.list){
            if(homeOnly&&!homeQueue.contains(row.optString("id")))continue;
            var copy=new JSONObject(row.toString());
            if(!id.equals(copy.optString("wrlQueue"))||!StationCopy.key(copy).equals(copy.optString("wrlKey")))copy.put("imported",true);
            rows.add(copy);
        }
        homeQueue.clear();
        var job=running=new WrlApi.Transfer();status.setText("Syncing WRL  ·  Checking for existing contacts…");
        Thread.ofVirtual().start(()->{
            try{
                var api=wrlRequest.apply(Vault.get(key),job);
                var result=LogSync.run(api,station,id,rows,true);
                SwingUtilities.invokeLater(()->{
                    if(job!=running)return;
                    try{
                        var existing=new HashSet<String>();var keys=new HashSet<String>();
                        for(var item:book.list){
                            String uuid=item.getString("id");existing.add(uuid);keys.add(StationCopy.key(item));
                            if(result.review().contains(uuid)&&id.equals(item.optString("wrlQueue"))&&StationCopy.key(item).equals(item.optString("wrlKey"))){
                                item.put("wrlConflict",id);item.remove("wrlQueue");item.remove("wrlKey");book.persist(item);
                            }
                            if(result.matched().contains(uuid)&&id.equals(item.optString("wrlQueue"))&&StationCopy.key(item).equals(item.optString("wrlKey"))){
                                item.remove("wrlQueue");item.remove("wrlKey");item.put("wrlSent",id);book.persist(item);
                            }
                        }
                        int received=0;
                        if(!homeOnly)for(var item:result.incoming()){
                            if(!existing.add(item.getString("id"))||!keys.add(StationCopy.key(item)))continue;
                            Files.writeString(book.folder.resolve(UUID.fromString(item.getString("id"))+".json"),item.toString(),StandardOpenOption.CREATE_NEW);
                            book.list.add(item);received++;
                        }
                        status.setText("WRL  ·  "+received+" received  ·  "+result.sent()+" sent  ·  "+result.conflicts()+" to review");
                    }catch(Exception e){app.error(e);}finally{book.refresh();running=null;if(again){again=false;sync(!auto.isSelected());}}
                });
            }catch(Exception e){failed(job,e);}
        });
    }
}
