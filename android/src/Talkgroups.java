package local.relay.voice;

import android.content.Context;
import android.util.AtomicFile;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class Talkgroups {
    static final ExecutorService io=Executors.newSingleThreadExecutor();
    static final String ADDRESS="https://api.brandmeister.network/v2/talkgroup/";
    static class Data {
        final List<Directory.Item> items;
        final long date;
        final boolean stale;
        Data(List<Directory.Item> items,long date,boolean stale){this.items=items;this.date=date;this.stale=stale;}
    }
    static List<Directory.Item> parse(byte[] bytes)throws Exception{
        JSONObject obj=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
        List<Directory.Item> items=new ArrayList<>();
        for(Iterator<String> it=obj.keys();it.hasNext();){
            String key=it.next();
            if(!key.matches("[1-9][0-9]{0,7}")||!(obj.opt(key) instanceof String))continue;
            int n=Integer.parseInt(key);
            String name=obj.optString(key).replaceAll("\\p{Cntrl}"," ").trim();
            if(n<Destination.PRIVATE&&!name.isEmpty()&&name.length()<=120)items.add(new Directory.Item(n,name));
        }
        if(items.size()<10)throw new IOException("Incomplete directory");
        items.sort(Comparator.comparingInt(i->i.n));return items;
    }
    static byte[] download()throws Exception{
        HttpsURLConnection c=(HttpsURLConnection)new URL(ADDRESS).openConnection();
        try{
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(8000);c.setReadTimeout(10000);
            if(c.getResponseCode()!=200)throw new IOException();
            try(InputStream input=c.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()){
                byte[] chunk=new byte[8192];int count;
                while((count=input.read(chunk))!=-1){
                    if(out.size()+count>1048576)throw new IOException();
                    out.write(chunk,0,count);
                }
                return out.toByteArray();
            }
        }finally{c.disconnect();}
    }
    static Data load(Context context,boolean force){
        AtomicFile file=new AtomicFile(new File(context.getFilesDir(),"brandmeister-directory.json"));
        long date=file.getBaseFile().lastModified();
        List<Directory.Item> cached=Collections.emptyList();
        try{cached=parse(file.readFully());}catch(Exception ignored){}
        if(!force&&!cached.isEmpty())return new Data(cached,date,false);
        try{
            byte[] bytes=download();List<Directory.Item> result=parse(bytes);
            FileOutputStream out=null;
            try{out=file.startWrite();out.write(bytes);file.finishWrite(out);}
            catch(IOException e){if(out!=null)file.failWrite(out);}
            return new Data(result,System.currentTimeMillis(),false);
        }catch(Exception e){return new Data(cached,date,true);}
    }
}
