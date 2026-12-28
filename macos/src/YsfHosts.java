package local.relay.voice;

import java.util.function.BooleanSupplier;
import java.io.*;
import java.util.*;

/** Shared on-demand Pi-Star directory. Never send a station identity in the request. */
final class YsfHosts {
    static final String URL_TEXT="https://www.pistar.uk/downloads/YSF_Hosts.txt";
    static final class Entry {
        final String id,name,host;
        final int port;
        Entry(String id,String name,String host,int port){
            this.id=id;this.name=name;this.host=host;this.port=port;
        }
    }
    private static final ReflectorDirectory<Map<String,Entry>> YSF=new ReflectorDirectory<>(
        URL_TEXT,"YSF directory unavailable",YsfHosts::parse);
    private static final ReflectorDirectory<Map<String,Entry>> NXDN=new ReflectorDirectory<>(
        "https://www.pistar.uk/downloads/NXDN_Hosts.txt","NXDN directory unavailable",in->parse(in,true));
    static Map<String,Entry> nxdn(BooleanSupplier running)throws IOException{return NXDN.get(running);}
    private static final ReflectorDirectory<Map<String,Entry>> P25=new ReflectorDirectory<>(
        "https://www.pistar.uk/downloads/P25_Hosts.txt","P25 directory unavailable",in->parse(in,true));
    static Map<String,Entry> parse(InputStream in)throws IOException{return parse(in,false);}
    static Map<String,Entry> parse(InputStream in,boolean p25)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        byte[] buffer=new byte[8192];
        for(int n;(n=in.read(buffer))!=-1;){
            if(out.size()+n>512*1024)throw new IOException("Oversized reflector directory");
            out.write(buffer,0,n);
        }
        Map<String,Entry> found=p25?new TreeMap<>(Comparator.comparingInt(Integer::parseInt)):new TreeMap<>();
        Set<String> seen=new HashSet<>();
        for(String line:out.toString("UTF-8").split("\\r?\\n")){
            if(line.startsWith("#")||line.length()>512)continue;
            String[] f=line.split(p25?"\t":";",-1);
            if(p25){
                if(f.length!=3||!f[0].matches("[1-9][0-9]{0,4}")||Integer.parseInt(f[0])>65535)continue;
                f=new String[]{f[0],"Talkgroup "+f[0],"",f[1],f[2],"",""};
            }
            if(f.length!=7||!p25&&!f[0].matches("[0-9]{5}")||!f[4].matches("[1-9][0-9]{3,4}"))continue;
            String id=f[0],name=f[1].trim(),host=f[3].toLowerCase(Locale.ROOT);
            int port=Integer.parseInt(f[4]);
            if(port<1024||port>65535||!name.matches("[ -~]{1,40}")||host.length()>253)continue;
            if(!XrfHosts.publicIPv4(host)&&!host.matches("([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}"))continue;
            if(!seen.add(id)){found.remove(id);continue;}
            found.put(id,new Entry(id,name,host,port));
        }
        if(found.isEmpty())throw new IOException("No usable reflector entries");
        return Collections.unmodifiableMap(found);
    }
    static Map<String,Entry> directory(boolean p25,BooleanSupplier running)throws IOException{
        return (p25?P25:YSF).get(running);
    }
}
