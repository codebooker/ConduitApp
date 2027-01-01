package local.relay.voice;

import org.json.*;
import java.awt.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import javax.swing.*;
import javax.swing.table.*;
import static java.nio.charset.StandardCharsets.UTF_8;

final class StationCopy {
    static boolean clean(String v){return !v.isEmpty()&&v.length()<=96&&!v.matches("(?s).*[\\p{Cc}\\p{Cf}].*");}
    static String key(JSONObject o){
        return StationHistory.key(o.optString("mine"),o.optString("peer"))+"\n"+o.optString("target")+"\n"+o.optLong("time")/1000+"\n"+o.optBoolean("radio");
    }
}

final class Contacts extends JPanel {
    final Conduit ui;
    final Path folder;
    final ArrayList<JSONObject> list=new ArrayList<>();
    final DefaultTableModel data=new DefaultTableModel(new String[]{"UTC","My call","Contact","Destination","Band","Grid","QRZ","WRL","DigiQSL"},0){
        public boolean isCellEditable(int r,int c){return false;}
    };
    final JTable table=new JTable(data){
        public boolean getScrollableTracksViewportWidth(){
            return getParent()!=null&&getParent().getWidth()>=getPreferredSize().width;
        }
        public String getToolTipText(java.awt.event.MouseEvent e){
            int r=rowAtPoint(e.getPoint()),c=columnAtPoint(e.getPoint());
            return r>=0&&c>=0&&convertColumnIndexToModel(c)==8?String.valueOf(getValueAt(r,c)):null;
        }
    };
    final JLabel empty=new JLabel("",SwingConstants.CENTER);
    final JButton editContact,sendQrz,sendWrl,sendDigi;
    void selectionChanged(){
        boolean selected=table.getSelectedRow()>=0;
        editContact.setEnabled(selected);sendQrz.setEnabled(selected);sendWrl.setEnabled(selected);sendDigi.setEnabled(selected);
        empty.setText(list.isEmpty()?"No confirmed contacts yet. Log a QSO after an exchange.":"No contacts match your search.");
        empty.setVisible(table.getRowCount()==0);
    }
    final World globe;
    record Draft(String mine,Journal.Entry entry,boolean radio){}
    final ArrayList<Draft> drafts=new ArrayList<>();
    final JButton review=Conduit.button("Drafts",this::review);
    void suggest(Journal.Entry e,long stamp){
        if(e==null||!ui.prefs.getBoolean("autoDrafts",false)||System.currentTimeMillis()-stamp>180000)return;
        String mine=upper(ui.station.call);
        if(!Contact.valid(mine)||mine.equals(ui.radio.resolve(e)))return;
        var draft=new Draft(mine,e,ui.session!=null&&ui.session.silent);if(drafts.contains(draft))return;
        drafts.add(0,draft);if(drafts.size()>50)drafts.removeLast();review.setText("Drafts ("+drafts.size()+")");
    }
    void review(){
        var choices=drafts.stream().filter(d->d.mine.equals(upper(ui.station.call))).toList();
        if(choices.isEmpty()){JOptionPane.showMessageDialog(ui,"No suggestions for this station. Enable drafts in Log options.");return;}
        var list=new JList<>(choices.stream().map(d->ui.radio.display(d.entry)+" · "+d.entry.target()+" · "+d.entry.time()).toArray(String[]::new));
        list.setSelectedIndex(0);
        int action=JOptionPane.showOptionDialog(ui,new Object[]{"Suggestions only · verify both stations before logging",new JScrollPane(list)},"Contact drafts",0,JOptionPane.PLAIN_MESSAGE,null,new String[]{"Review","Dismiss","Cancel"},"Review");
        if(list.getSelectedIndex()<0)return;
        var d=choices.get(list.getSelectedIndex());
        if(action==0)edit(null,d.entry);else if(action==1)drafts.remove(d);
        review.setText("Drafts ("+drafts.size()+")");
    }
    Contacts(Conduit ui)throws Exception{
        super(new BorderLayout(0,8));this.ui=ui;
        folder=Files.createDirectories(ui.journal.dir.resolveSibling("Contacts"));
        try(var files=Files.list(folder)){
            for(Path path:files.filter(p->p.toString().endsWith(".json")).toList())
                try{list.add(new JSONObject(Files.readString(path)));}catch(Exception ignored){}
        }
        var menu=new JPopupMenu();
        menu.add("Preferred name").addActionListener(e->selected(row->ui.radio.editName(row.optString("peer"))));
        menu.add("Caller grid").addActionListener(e->selected(row->ui.desk.face.editGrid(row.optString("peer"))));
        table.setComponentPopupMenu(menu);
        table.addMouseListener(new java.awt.event.MouseAdapter(){public void mousePressed(java.awt.event.MouseEvent e){
            int row=table.rowAtPoint(e.getPoint());if(row>=0&&SwingUtilities.isRightMouseButton(e))table.setRowSelectionInterval(row,row);
        }});
        table.setAutoCreateRowSorter(true);table.setRowHeight(31);
        table.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        int[] widths={177,98,105,149,75,103,75,75,196};
        for(int i=0;i<widths.length;i++)table.getColumnModel().getColumn(i).setPreferredWidth(widths[i]);
        var search=new JTextField();search.putClientProperty("JTextField.placeholderText","Search confirmed contacts");
        Conduit.watch(search,()->{
            ((TableRowSorter<?>)table.getRowSorter()).setRowFilter(RowFilter.regexFilter("(?i)"+java.util.regex.Pattern.quote(search.getText())));
            selectionChanged();
        });
        var results=new JPanel(new BorderLayout());
        empty.setBorder(BorderFactory.createEmptyBorder(10,2,10,2));
        results.add(empty,BorderLayout.NORTH);results.add(new JScrollPane(table));
        add(search,BorderLayout.NORTH);add(results);
        JPanel toolbar=new JPanel(new GridLayout(0,4,6,5)){
            public void doLayout(){
                GridLayout grid=(GridLayout)getLayout();
                int widest=0;
                for(Component c:getComponents())widest=Math.max(widest,c.getPreferredSize().width);
                int cols=getWidth()>=8*widest+42?8:4;
                if(grid.getColumns()!=cols){grid.setColumns(cols);revalidate();}
                super.doLayout();
            }
        };
        toolbar.add(Conduit.button("Log QSO",()->edit(null,null)));
        toolbar.add(review);toolbar.add(editContact=Conduit.button("Edit",()->selected(o->edit(o,null))));
        toolbar.add(Conduit.button("Export",this::export));
        toolbar.add(sendQrz=Conduit.button("QRZ",()->selected(o->ui.books.sendQrz(o,false))));
        toolbar.add(sendWrl=Conduit.button("WRL",()->selected(this::sendWrl)));
        table.getSelectionModel().addListSelectionListener(e->selectionChanged());
        toolbar.add(sendDigi=Conduit.button("DigiQSL",()->selected(o->ui.books.digi.manual(o))));
        toolbar.add(Conduit.button("Sync settings",()->ui.desk.open(ui.books)));
        for(var c:toolbar.getComponents())((JButton)c).setMargin(new Insets(7,6,7,6));
        add(toolbar,BorderLayout.SOUTH);
        globe=new World(this);refresh();
    }
    String wrlState(JSONObject row){
        if(ui.books==null||!ui.books.call.equals(row.optString("mine")))return "—";
        String id=ui.books.bookId();if(id.isEmpty())return "—";
        if(id.equals(row.optString("wrlConflict")))return "Review";
        if(id.equals(row.optString("wrlSent")))return "Sent";
        if(id.equals(row.optString("wrlQueue")))return StationCopy.key(row).equals(row.optString("wrlKey"))?"Queued":"Review";
        return row.optBoolean("fromWRL")?"Imported":"—";
    }
    String displayGrid(JSONObject row){
        String grid=row.optString("grid"),estimate=row.optString("estimate");
        if(Bearing.valid(grid))return grid;
        String local=GridLookup.saved(ui,row.optString("mine"),row.optString("peer"));
        if(Bearing.valid(local)&&local.length()>estimate.length())estimate=local;
        return Bearing.valid(estimate)?"≈ "+estimate:"";
    }
    void refresh(){
        data.setRowCount(0);list.sort(Comparator.comparingLong(o->-o.optLong("time")));
        for(var o:list)data.addRow(new Object[]{Contact.utc(o.optLong("time"),"yyyy-MM-dd HH:mm"),o.optString("mine"),o.optString("peer"),o.optString("target"),o.optString("band"),displayGrid(o),o.optBoolean("sent")?"Sent":ui.books!=null&&ui.books.uploading.contains(o.optString("id"))?"Sending":o.optBoolean("qrzFound")?"Found":o.has("qrzIssue")?"Check":"—",wrlState(o),ui.books==null?"—":ui.books.digi.state(o)});
        selectionChanged();globe.repaint();
    }
    void selected(java.util.function.Consumer<JSONObject> r){
        int i=table.getSelectedRow();
        if(i<0)ui.status("Select a contact first");else r.accept(list.get(table.convertRowIndexToModel(i)));
    }
    void persist(JSONObject row)throws IOException{
        var dest=folder.resolve(UUID.fromString(row.getString("id"))+".json");
        var tmp=Files.createTempFile(folder,"save-",".tmp");
        try{
            Files.writeString(tmp,row.toString());Files.move(tmp,dest,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(tmp);}
    }
    private void retireDrafts(String mine,String peer,String target,boolean radio,long heard){
        drafts.removeIf(d->{
            String key=d.entry.key();
            long time;
            try{time=Long.parseLong(key.split("-",2)[0]);}catch(NumberFormatException invalid){return false;}
            return Contact.duplicate(mine,peer,target,radio,heard,d.mine,ui.radio.resolve(d.entry),d.entry.target(),d.radio,time);
        });
        review.setText("Drafts ("+drafts.size()+")");
    }
    void logCaller(Journal.Entry entry,String peer){
        try{
            String mine=ui.session.link.call,band=ui.books.defaultBand();
            long time=Long.parseLong(entry.key().split("-",2)[0]);
            if(!Contact.valid(peer)||!Contact.valid(mine)||mine.equals(peer)){edit(null,entry);return;}
            for(var row:list)if(Contact.duplicate(mine,peer,entry.target(),ui.session.silent,time,row.optString("mine"),row.optString("peer"),row.optString("target"),row.optBoolean("radio"),row.optLong("time"))){
                retireDrafts(mine,peer,entry.target(),ui.session.silent,time);
                ui.status("Already logged · "+peer);return;
            }
            var item=new JSONObject().put("mine",mine).put("peer",peer).put("id",UUID.randomUUID().toString())
                .put("target",entry.target()).put("band",band).put("time",time).put("saved",true).put("radio",ui.session.silent);
            item.put("grid",ui.desk.face.gridFor(peer));
            persist(item);list.add(item);retireDrafts(mine,peer,entry.target(),ui.session.silent,time);
            ui.desk.face.grids.rememberCity(mine,peer,ui.desk.face.grids.place(peer,"",entry));refresh();ui.status("Saved locally · "+peer);
            ui.desk.face.grids.logged(item);
            ui.books.homeSaved(item);
        }catch(Exception ex){ui.error(ex);}
    }
    void edit(JSONObject old,Journal.Entry e){
        if(old!=null&&(ui.books.uploading.contains(old.optString("id"))||ui.books.running!=null)){
            ui.status("Wait for logbook sync to finish");return;
        }
        try{
            var o=old==null?new JSONObject():new JSONObject(old.toString());
            JTextField mine=new JTextField(o.optString("mine",ui.station.call.getText()));
            JTextField peer=new JTextField(o.optString("peer",e==null?"":ui.radio.resolve(e)));
            String dest=e==null?"":e.target();
            if(dest.isBlank())try{dest=Destination.target(ui.station.destination());}catch(Exception ignored){}
            JTextField target=new JTextField(o.optString("target",dest));
            JTextField band=new JTextField(o.optString("band",ui.books.defaultBand())),grid=new JTextField(o.optString("grid",ui.desk.face.gridFor(upper(peer))));
            long when=o.optLong("time",e==null?System.currentTimeMillis():Long.parseLong(e.key().split("-")[0]));
            var date=new JSpinner(new SpinnerDateModel(new Date(when),null,null,Calendar.MINUTE));
            date.setEditor(new JSpinner.DateEditor(date,"yyyy-MM-dd HH:mm:ss"));
            var radio=new JCheckBox("External radio contact",o.optBoolean("radio"));
            var lookup=Conduit.button("Look up missing grid",()->{
                String call=upper(peer);
                if(!grid.getText().isBlank())return;
                ui.desk.face.grids.preview(call,loc->{
                    if(!grid.isShowing()||!upper(peer).equals(call)||!grid.getText().isBlank())return;
                    if(loc.isEmpty())JOptionPane.showMessageDialog(grid,"No grid found. Check Grid lookup services in Settings.");
                    else grid.setText(loc);
                });
            });
            Object[] fields={"My call",mine,"Contact call",peer,"Destination",target,"Local date and time",date,"Band (optional, e.g. 70CM)",band,"Grid locator",grid,lookup,radio};
            while(JOptionPane.showConfirmDialog(ui,fields,"Log contact",JOptionPane.OK_CANCEL_OPTION)==0){
                try{
                    date.commitEdit();
                    String a=upper(mine),b=upper(peer),t=target.getText().trim(),g=upper(grid),freq=upper(band);
                    long time=((Date)date.getValue()).getTime();
                    if(!StationCopy.clean(t)||t.contains("<")||t.contains(">"))throw new IllegalArgumentException("Check destination");
                    Contact.adif(a,b,t,time,freq);
                    if(!g.isEmpty()&&!Bearing.valid(g))throw new IllegalArgumentException("Use a four or six character grid");
                    boolean dup=false;
                    for(var entry:list)if(entry!=old&&Contact.duplicate(a,b,t,radio.isSelected(),time,entry.getString("mine"),entry.getString("peer"),entry.getString("target"),entry.optBoolean("radio"),entry.getLong("time")))dup=true;
                    if(dup&&JOptionPane.showConfirmDialog(ui,"A similar contact already exists. Save another?","Check contact",JOptionPane.YES_NO_OPTION)!=0)continue;
                    if(old==null)o.put("id",UUID.randomUUID().toString());
                    o.put("time",time).put("saved",true).put("mine",a).put("peer",b).put("target",t).put("radio",radio.isSelected()).put("grid",g).put("band",freq);
                    if(old!=null){if(!b.equals(old.optString("peer"))||!a.equals(old.optString("mine")))o.remove("estimate");o.remove("wrlConflict");o.remove("wrlQueue");o.remove("wrlKey");}
                    persist(o);
                    if(e!=null)ui.desk.face.grids.rememberCity(a,b,ui.desk.face.grids.place(b,"",e));
                    if(e!=null)drafts.removeIf(d->d.entry.key().equals(e.key())&&d.mine.equals(a));
                    list.remove(old);list.add(o);refresh();ui.desk.face.grids.logged(o);ui.books.saved(o,old==null);ui.desk.showPage(2);ui.tabs.setSelectedComponent(this);return;
                }catch(Exception ex){ui.error(ex);}
            }
        }catch(Exception ex){ui.error(ex);}
    }
    static String upper(JTextField f){return f.getText().trim().toUpperCase(Locale.ROOT);}
    void request(String url,java.util.function.Consumer<JSONObject> apply){
        Thread.ofVirtual().start(()->{
            try{
                HttpURLConnection c=(HttpURLConnection)URI.create(url).toURL().openConnection();
                c.setConnectTimeout(5000);c.setReadTimeout(6000);c.setInstanceFollowRedirects(false);
                try(var stream=c.getInputStream()){
                    byte[] bytes=stream.readNBytes(65537);
                    if(bytes.length>65536)throw new IOException("Response too large");
                    var json=new JSONObject(new String(bytes,UTF_8));
                    SwingUtilities.invokeLater(()->{try{apply.accept(json);}catch(Exception ex){ui.error(ex);}});
                }finally{c.disconnect();}
            }catch(Exception ex){SwingUtilities.invokeLater(()->ui.error(ex));}
        });
    }
    void export(){
        String[] formats={"CSV","ADIF","LoTW ADIF (contacts with band)"};
        int kind=JOptionPane.showOptionDialog(ui,"Export all confirmed contacts","Contact log",JOptionPane.DEFAULT_OPTION,JOptionPane.PLAIN_MESSAGE,null,formats,formats[0]);
        if(kind<0)return;
        File out=ui.journal.choose("Contacts."+(kind==0?"csv":"adi"));if(out==null)return;
        try(var writer=Files.newBufferedWriter(out.toPath())){
            writer.write(LogExport.header(kind));int count=0;
            for(var o:list){
                String row=LogExport.row(kind,o.getString("mine"),o.getString("peer"),o.getString("target"),o.getLong("time"),o.optString("band"),o.optBoolean("radio"),false);
                if(!row.isEmpty()){writer.write(row);count++;}
            }
            ui.status(count+" exported • "+(list.size()-count)+" skipped");
        }catch(Exception ex){ui.error(ex);}
    }
    void sendWrl(JSONObject o){
        var accounts=ui.books;
        if(!accounts.auto.isEnabled()||!WrlContact.eligible(o,accounts.call)){
            ui.error(new IOException("Choose a WRL book and an internet contact for the current station."));return;
        }
        if(accounts.running!=null||!accounts.confirm("Check and send "+o.optString("peer")+" if missing in WRL?\n70 cm / 440 MHz are internet placeholders."))return;
        var job=accounts.running=new WrlApi.Transfer();
        String id=accounts.bookId(),slot=accounts.slot(true);
        Thread.ofVirtual().start(()->{
            try{
                String message=WrlApi.verifyOne(Logbooks.request(Vault.get(slot),job),o,id);
                SwingUtilities.invokeLater(()->{
                    if(accounts.running==job){accounts.running=null;JOptionPane.showMessageDialog(ui,message);}
                });
            }catch(Exception ex){accounts.failed(job,ex);SwingUtilities.invokeLater(()->ui.status("WRL check failed · Review settings"));}
        });
    }
}
