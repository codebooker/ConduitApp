package local.relay.voice;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** Independent NXDN namespace. Download the public list without sending heard IDs.
 * Retain only station identifiers and given names, never locations or surnames. */
final class NxdnDirectory {
    static final class Station {
        final String call,first;
        Station(String call,String first){this.call=call;this.first=first;}
    }
    private static final Station CONFLICT=new Station("","");
    private final Station[] rows=new Station[65535];
    private static final ReflectorDirectory<NxdnDirectory> feed=new ReflectorDirectory<>(
        "https://www.pistar.uk/downloads/NXDN.csv","NXDN caller directory unavailable",NxdnDirectory::parse);
    static volatile NxdnDirectory current=new NxdnDirectory();
    private static volatile long refreshAt;
    static boolean due(){return Master.now()>=refreshAt;}
    static void refresh(java.util.function.BooleanSupplier active)throws IOException{
        NxdnDirectory result=feed.get(active);
        if(active.getAsBoolean()){
            current=result;
            refreshAt=Master.now()+86400000L;
        }
    }
    Station find(int id){
        if(id<=0||id>=rows.length)return null;
        Station row=rows[id];
        return row==CONFLICT?null:row;
    }
    String display(String number){
        Station s=find(Nxdn.radioId(number));
        return s==null?number:s.call;
    }
    static NxdnDirectory parse(InputStream source)throws IOException{
        ByteArrayOutputStream data=new ByteArrayOutputStream();
        byte[] block=new byte[16384];
        for(int n;(n=source.read(block))!=-1;){
            if(data.size()+n>4194304)throw new IOException("NXDN directory too large");
            data.write(block,0,n);
        }
        BufferedReader in=new BufferedReader(new InputStreamReader(
            new ByteArrayInputStream(data.toByteArray()),StandardCharsets.UTF_8));
        String header=in.readLine();
        if(header==null||!header.replace("\ufeff","").startsWith("RADIO_ID,CALLSIGN,FIRST_NAME,"))
            throw new IOException("Invalid NXDN directory");
        NxdnDirectory result=new NxdnDirectory();
        int count=0;
        for(String line;(line=in.readLine())!=null;){
            if(line.length()>1024)continue;
            int a=line.indexOf(','),b=line.indexOf(',',a+1),c=line.indexOf(',',b+1);
            if(a<=0||a>5||b<=a+1||c<=b)continue;
            int id=Nxdn.radioId(line.substring(0,a));
            String call=line.substring(a+1,b).trim().toUpperCase(Locale.ROOT);
            if(id==0||!Contact.valid(call))continue;
            String first=CallerName.clean(line.substring(b+1,c));
            Station old=result.rows[id];
            if(old==null){result.rows[id]=new Station(call,first);count++;}
            else if(old!=CONFLICT){
                if(!old.call.equals(call)){result.rows[id]=CONFLICT;count--;}
                else if(!old.first.equalsIgnoreCase(first))result.rows[id]=new Station(call,"");
            }
        }
        if(count==0)throw new IOException("Empty NXDN directory");
        return result;
    }
}
