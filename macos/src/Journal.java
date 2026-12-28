package local.relay.voice;

import com.google.gson.Gson;
import java.awt.*;
import java.io.*;
import java.nio.file.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import javax.sound.sampled.*;
import javax.swing.*;
import javax.swing.table.*;

final class Journal extends JPanel {
    static native byte[] words(java.nio.ByteBuffer model,String path,int rate);
    final Path dir=Boolean.getBoolean("conduit.layoutTest")?Path.of("build",Conduit.profile.name(),"Log"):Path.of(System.getProperty("user.home"),"Library","Application Support","Conduit","Log");
    final Conduit ui;
    final ArrayList<Entry> rows=new ArrayList<>();
    final DefaultTableModel model=new DefaultTableModel(new String[]{"Local time","Station","Destination","Duration","Notes / transcript"},0){
        public boolean isCellEditable(int row,int col){return false;}
    };
    final JTable table=new JTable(model){
        protected void paintComponent(Graphics g){
            super.paintComponent(g);
            if(getRowCount()!=0)return;
            g.setColor(Conduit.MUTED);
            String text=recordingsOnly?"No matching recordings · Check Log options":model.getRowCount()==0?"Received calls will appear here":"No calls match your search";
            g.drawString(text,(getWidth()-g.getFontMetrics().stringWidth(text))/2,getHeight()/2);
        }
    };
    final Gson gson=new Gson();
    record Entry(String key,String time,String caller,String target,int seconds,String notes,String mode){
        Entry(String key,String time,String caller,String target,int seconds,String notes){
            this(key,time,caller,target,seconds,notes,null);
        }
        String lookup(){
            if(mode!=null)try{return CallerDirectory.type(QuickTune.Mode.valueOf(mode));}catch(IllegalArgumentException ex){return "";}
            if(target==null)return "";
            if(Destination.nxdn(target))return "nxdnNames";
            if(Destination.star(target))return "starNames";
            if(Destination.m17(target))return "m17Names";
            if(Destination.ysf(target))return "ysfNames";
            return Destination.p25(target)||target.startsWith("TG ")?"liveDirectory":"";
        }
    }
    final JTextField search=new JTextField();
    boolean recordingsOnly;
    String label(Entry e){
        if(ui.radio==null)return e.caller();
        String value=ui.radio.display(e);
        return value.equals(e.caller())||!e.caller().matches("[0-9]+")?value:value+" · "+e.caller();
    }
    void refreshNames(){
        int index=table.getSelectedRow(),selected=index<0?-1:table.convertRowIndexToModel(index);
        for(int i=0;i<rows.size();i++){
            String name=label(rows.get(i));
            if(!name.equals(model.getValueAt(i,1)))model.setValueAt(name,i,1);
        }
        filter();
        if(selected>=0){int view=table.convertRowIndexToView(selected);if(view>=0)table.setRowSelectionInterval(view,view);}
    }
    void filter(){
        String query=search.getText().toLowerCase(Locale.ROOT);
        ((TableRowSorter<?>)table.getRowSorter()).setRowFilter(new RowFilter<TableModel,Integer>(){
            public boolean include(RowFilter.Entry<? extends TableModel,? extends Integer> row){
                var e=rows.get(row.getIdentifier());
                if(recordingsOnly&&!availableQuiet(e))return false;
                for(int i=0;i<row.getValueCount();i++)if(row.getStringValue(i).toLowerCase(Locale.ROOT).contains(query))return true;
                return false;
            }
        });
    }
    final SpeechModels models;
    Journal(Conduit ui)throws IOException{
        super(new BorderLayout(0,10));this.ui=ui;
        Files.createDirectories(dir);
        models=new SpeechModels(ui.prefs,dir.resolveSibling("Models"));
        try(var files=Files.list(dir)){
            for(Path path:files.filter(p->p.toString().endsWith(".json")).sorted().toList()){
                try{
                    Entry e=gson.fromJson(Files.readString(path),Entry.class);
                    if(e.caller()!=null&&e.target()!=null&&path.getFileName().toString().equals(e.key()+".json")&&e.key().matches("[0-9a-f-]+"))insert(e);
                }catch(Exception ignored){}
            }
        }
        table.addMouseListener(new java.awt.event.MouseAdapter(){public void mouseClicked(java.awt.event.MouseEvent event){
            if(event.getClickCount()==2&&table.rowAtPoint(event.getPoint())>=0)selected(ui.radio::callerMenu);
        }});
        table.setFillsViewportHeight(true);table.setAutoCreateRowSorter(true);table.setRowHeight(32);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.getColumnModel().getColumn(0).setPreferredWidth(145);
        table.getColumnModel().getColumn(4).setPreferredWidth(240);

        search.putClientProperty("JTextField.placeholderText","Search calls, destinations and transcripts");
        Conduit.watch(search,this::filter);
        add(search,BorderLayout.NORTH);add(new JScrollPane(table));
        JPanel buttons=new JPanel(new GridLayout(1,0,4,0));
        buttons.add(Conduit.button("Log QSO",()->selected(e->ui.contacts.edit(null,e))));
        buttons.add(Conduit.button("Replay",()->selected(this::play)));
        buttons.add(Conduit.button("Stop",ui.replayAudio::stop));
        buttons.add(Conduit.button("Notes",()->selected(this::notes)));
        buttons.add(Conduit.button("Transcribe",()->selected(this::transcribe)));
        buttons.add(Conduit.button("Save WAV",()->selected(this::wave)));
        var csv=Conduit.button("Call CSV",this::export);csv.setToolTipText("Export all call history as CSV");buttons.add(csv);
        for(var b:buttons.getComponents())((JButton)b).setMargin(new Insets(5,2,5,2));
        add(buttons,BorderLayout.SOUTH);
    }
    void insert(Entry e){
        rows.add(0,e);
        model.insertRow(0,new Object[]{e.time(),label(e),e.target(),e.seconds()+" s",e.notes()});
    }
    void addCall(Entry live,byte[] audio,int duration){
        String key=live.key();
        Entry e=new Entry(key,live.time(),live.caller(),live.target(),duration,"",live.mode());
        try{
            if(ui.recordings.isSelected()&&audio.length>0)Files.write(file(e),audio);
            Files.writeString(dir.resolve(key+".json"),gson.toJson(e));insert(e);
            if(ui.radio.words.isSelected()&&availableQuiet(e)){pending.addLast(e);nextTranscript();}
        }catch(IOException ex){ui.error(ex);}
    }
    Path file(Entry e){return dir.resolve(e.key()+".pcm");}
    void selected(java.util.function.Consumer<Entry> action){
        int i=table.getSelectedRow();
        if(i<0){ui.status("Select a call in the log first");return;}
        action.accept(rows.get(table.convertRowIndexToModel(i)));
    }
    void update(Entry e,String text){
        int i=rows.indexOf(e);if(i<0)return;
        Entry next=new Entry(e.key(),e.time(),e.caller(),e.target(),e.seconds(),text,e.mode());
        try{
            Files.writeString(dir.resolve(e.key()+".json"),gson.toJson(next));
            rows.set(i,next);model.setValueAt(text,i,4);
        }catch(IOException ex){ui.error(ex);}
    }
    void notes(Entry e){
        var area=new JTextArea(e.notes(),10,44);area.setLineWrap(true);area.setWrapStyleWord(true);
        if(JOptionPane.showConfirmDialog(ui,new JScrollPane(area),label(e)+" • "+e.target(),JOptionPane.OK_CANCEL_OPTION)==0)update(e,area.getText());
    }
    boolean availableQuiet(Entry e){return Files.exists(file(e));}
    boolean available(Entry e){
        if(Files.exists(file(e)))return true;
        ui.status("No audio saved for this entry");return false;
    }
    void play(Entry e){
        var path=file(e);
        ui.replayAudio.play(()->Files.readAllBytes(path));
    }
    boolean working;
    final ArrayDeque<Entry> pending=new ArrayDeque<>();
    void nextTranscript(){
        while(!working&&!pending.isEmpty()){
            var e=pending.removeFirst();if(rows.contains(e)&&availableQuiet(e))transcribe(e);
        }
    }
    void transcribe(Entry e){
        if(!available(e)||working)return;
        var selected=models.active();
        if(!models.ready(selected)){ui.status("Speech model unavailable");return;}
        var model=models.path(selected);
        working=true;ui.status("Transcribing with "+selected.title+"…");
        Thread.ofPlatform().daemon().start(()->{
            try(var arena=java.lang.foreign.Arena.ofConfined()){
                var snapshot=VerifiedModel.read(arena,model,selected);
                String text=new String(words(snapshot,file(e).toString(),8000),java.nio.charset.StandardCharsets.UTF_8).trim();
                SwingUtilities.invokeLater(()->{
                    if(!text.isBlank()){update(e,(e.notes()+"\n"+text).trim());ui.status("Transcription saved");}
                    else ui.status("No speech detected");
                });
            }catch(IOException ex){SwingUtilities.invokeLater(()->{models.rejected(selected);ui.error(ex);});}
            catch(Throwable ex){SwingUtilities.invokeLater(()->ui.error(ex));}
            finally{SwingUtilities.invokeLater(()->{working=false;nextTranscript();});}
        });
    }
    File choose(String name){
        var chooser=new JFileChooser();chooser.setSelectedFile(new File(name));
        if(chooser.showSaveDialog(ui)!=JFileChooser.APPROVE_OPTION)return null;
        File f=chooser.getSelectedFile();
        if(f.exists()&&JOptionPane.showConfirmDialog(ui,"Replace "+f.getName()+"?","Export",JOptionPane.YES_NO_OPTION)!=0)return null;
        return f;
    }
    void wave(Entry e){
        if(!available(e))return;
        File f=choose("Conduit-"+e.key()+".wav");if(f==null)return;
        try{writeWave(file(e),f);}catch(Exception ex){ui.error(ex);}
    }
    static void writeWave(Path raw,File file)throws IOException{
        try(var audio=new AudioInputStream(Files.newInputStream(raw),Session.OUT,Files.size(raw)/2)){
            AudioSystem.write(audio,AudioFileFormat.Type.WAVE,file);
        }
    }
    static String csv(String value){
        if(value.matches("(?s)^[=+@\\-\\t\\r].*"))value="'"+value;
        return "\""+value.replace("\"","\"\"")+"\"";
    }
    void export(){
        File f=choose("Conduit-call-history.csv");if(f==null)return;
        try(var out=Files.newBufferedWriter(f.toPath())){
            out.write("Local time,Station,Destination,Seconds,Notes\r\n");
            for(var e:rows)out.write(csv(e.time())+","+csv(e.caller())+","+csv(e.target())+","+e.seconds()+","+csv(e.notes())+"\r\n");
        }catch(IOException ex){ui.error(ex);}
    }
}
