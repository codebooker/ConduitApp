package local.relay.voice;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.HexFormat;
import java.util.function.IntConsumer;
import java.util.prefs.Preferences;
import javax.swing.*;

final class SpeechModels {
    enum Model {
        TINY("Tiny",77704715,"921E4CF8686FDD993DCD081A5DA5B6C365BFDE1162E72B08D75AC75289920B1F"),
        BASE("Base",147964211,"A03779C86DF3323075F5E796CB2CE5029F00EC8869EEE3FDFB897AFE36C6D002"),
        SMALL("Small",487614201,"C6138D6D58ECC8322097E0F987C32F1BE8BB0A18532A3F88F734D1BBF9C41E5D");
        final String title,hash,file;
        final int bytes;
        Model(String title,int bytes,String hash){
            this.title=title;this.bytes=bytes;this.hash=hash;
            file=title.toLowerCase(java.util.Locale.ROOT)+".en.bin";
        }
    }
    static Model recommend(int threads,long ramGiB){
        if(threads>=12&&ramGiB>=16)return Model.SMALL;
        if(threads>=4&&ramGiB>=8)return Model.BASE;
        return Model.TINY;
    }
    static Model recommend(int threads,long ramGiB,boolean accelerated){
        return accelerated?recommend(threads,ramGiB):Model.TINY;
    }
    static long ram(){
        var os=java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        return os instanceof com.sun.management.OperatingSystemMXBean pc ?
            Math.round(pc.getTotalMemorySize()/1073741824.0):0;
    }
    final Preferences prefs;
    final Path dir;
    final int threads=Runtime.getRuntime().availableProcessors();
    final long memory=ram();
    final Model recommended=recommend(threads,memory,SpeechEngine.capable());
    final JComboBox<String> choice=new JComboBox<>(new String[]{"Auto · "+recommended.title,"Tiny","Base","Small"});
    final JLabel status=new JLabel();
    final JButton install=new JButton();
    SwingWorker<Void,Integer> worker;

    SpeechModels(Preferences prefs,Path dir){
        this.prefs=prefs;this.dir=dir;
        try{choice.setSelectedIndex(Model.valueOf(prefs.get("speechModel","AUTO")).ordinal()+1);}
        catch(IllegalArgumentException ignored){choice.setSelectedIndex(0);}
        choice.addActionListener(e->{
            prefs.put("speechModel",choice.getSelectedIndex()==0?"AUTO":target().name());
            refresh();
        });
        install.addActionListener(e->{if(worker==null)download();else worker.cancel(true);});
        refresh();
    }
    Model target(){return choice.getSelectedIndex()==0?recommended:Model.values()[choice.getSelectedIndex()-1];}
    Path path(Model m){
        return (m==Model.TINY?Path.of(System.getProperty("java.library.path")):dir).resolve(m.file);
    }
    private final java.util.Set<Model> rejected=java.util.concurrent.ConcurrentHashMap.newKeySet();
    // Hold the verified file against replacement or writes until Whisper closes it.
    static InputStream verified(Model m,Path path)throws IOException{
        var in=Files.newInputStream(path,StandardOpenOption.READ,
            com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE,com.sun.nio.file.ExtendedOpenOption.NOSHARE_DELETE);
        try{
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];
            int remaining=m.bytes;
            while(remaining>0){
                int n=in.read(buffer,0,Math.min(buffer.length,remaining));
                if(n<0)break;
                digest.update(buffer,0,n);remaining-=n;
            }
            if(remaining!=0||in.read()!=-1||!m.hash.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest())))
                throw new IOException(m.title+" speech model failed verification. "+(m==Model.TINY?
                    "Repair the installation.":"Download it again in Settings."));
            return in;
        }catch(IOException|RuntimeException failure){in.close();throw failure;}
        catch(NoSuchAlgorithmException impossible){in.close();throw new AssertionError(impossible);}
    }
    InputStream openVerified(Model m)throws IOException{
        try{return verified(m,path(m));}
        catch(IOException failure){
            rejected.add(m);SwingUtilities.invokeLater(this::refresh);throw failure;
        }
    }
    boolean ready(Model m){
        if(rejected.contains(m))return false;
        try{return Files.size(path(m))==m.bytes;}catch(IOException ex){return false;}
    }
    Model active(){
        Model m=target();
        if(ready(m))return m;
        if(m==Model.SMALL&&ready(Model.BASE))return Model.BASE;
        return Model.TINY;
    }
    void refresh(){
        Model wanted=target(),current=active();
        boolean available=ready(wanted);
        status.setText(ready(current)?"Using "+current.title+" · English":"Model unavailable");
        install.setEnabled(!available&&wanted!=Model.TINY);
        install.setText(available?"Installed":wanted==Model.TINY?"Repair installation":
            "Download "+wanted.title+" · "+Math.round(wanted.bytes/1048576.0)+" MiB");
    }
    void download(){
        var model=target();
        if(model==Model.TINY)return;
        choice.setEnabled(false);install.setText("Cancel download");status.setText("Connecting…");
        worker=new SwingWorker<>(){
            protected Void doInBackground()throws Exception{
                fetch(model,this::publish);return null;
            }
            protected void process(java.util.List<Integer> values){
                if(worker==this)status.setText(model.title+" · "+values.getLast()+"%");
            }
            protected void done(){
                worker=null;choice.setEnabled(true);refresh();
                if(isCancelled())return;
                try{get();}catch(Exception e){
                    JOptionPane.showMessageDialog(choice,"Download failed. "+status.getText()+".\nCheck your connection and free disk space, then retry.",
                        "Speech model",JOptionPane.WARNING_MESSAGE);
                }
            }
        };
        worker.execute();
    }
    void fetch(Model m,IntConsumer progress)throws Exception{
        if(m==Model.TINY)throw new IllegalArgumentException();
        var url=URI.create("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-"+m.file).toURL();
        var conn=(HttpURLConnection)url.openConnection();
        conn.setConnectTimeout(15000);conn.setReadTimeout(30000);
        try(var in=conn.getInputStream()){store(m,in,progress);}
        finally{conn.disconnect();}
    }
    void store(Model m,InputStream in,IntConsumer progress)throws Exception{
        if(m==Model.TINY)throw new IllegalArgumentException();
        Files.createDirectories(dir);
        var temp=Files.createTempFile(dir,m.file,".part");
        try{
            var digest=MessageDigest.getInstance("SHA-256");
            long count=0;int percent=-1;
            try(var out=new DigestOutputStream(Files.newOutputStream(temp),digest)){
                byte[] buffer=new byte[65536];
                for(int n;(n=in.read(buffer))!=-1;){
                    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    count+=n;if(count>m.bytes)throw new IOException("Model too large");
                    out.write(buffer,0,n);
                    int p=(int)(count*100/m.bytes);
                    if(p!=percent)progress.accept(percent=p);
                }
            }
            if(count!=m.bytes||!m.hash.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest())))
                throw new IOException("Model checksum mismatch");
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            Files.move(temp,path(m),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            rejected.remove(m);
        }finally{Files.deleteIfExists(temp);}
    }
}
