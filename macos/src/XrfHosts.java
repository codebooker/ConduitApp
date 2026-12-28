package local.relay.voice;
import java.util.function.BooleanSupplier;
import java.io.*;
import java.util.*;

/** On-demand numeric DExtra directory. The download never includes a call sign. */
final class XrfHosts {
    static final String URL_TEXT="https://www.pistar.uk/downloads/DExtra_Hosts.txt";
    private static final ReflectorDirectory<Map<String,String>> hosts=new ReflectorDirectory<>(
        URL_TEXT,"Directory unavailable",XrfHosts::parse);
    static boolean publicIPv4(String ip){
        String[] p=ip.split("\\.",-1);
        if(p.length!=4)return false;
        for(String s:p)if(!s.matches("0|[1-9][0-9]{0,2}")||Integer.parseInt(s)>255)return false;
        int a=Integer.parseInt(p[0]),b=Integer.parseInt(p[1]),c=Integer.parseInt(p[2]);
        return a>0&&a<224&&a!=10&&a!=127&&!(a==100&&b>=64&&b<=127)&&
            !(a==169&&b==254)&&!(a==172&&b>=16&&b<=31)&&
            !(a==192&&(b==168||b==0||b==88&&c==99))&&!(a==198&&(b==18||b==19||b==51&&c==100))&&
            !(a==203&&b==0&&c==113);
    }
    static Map<String,String> parse(InputStream in)throws IOException{
        byte[] buffer=new byte[4096];ByteArrayOutputStream out=new ByteArrayOutputStream();
        for(int n;(n=in.read(buffer))!=-1;){
            if(out.size()+n>256*1024)throw new IOException("Oversized directory");
            out.write(buffer,0,n);
        }
        Map<String,String> map=new HashMap<>();
        for(String line:out.toString("US-ASCII").split("\n")){
            String[] parts=line.trim().split("\\s+");
            if(parts.length>=2&&parts[0].matches("XRF[0-9]{3}")&&publicIPv4(parts[1]))
                map.putIfAbsent(parts[0],parts[1]);
        }
        if(map.isEmpty())throw new IOException("No XRF entries");
        return map;
    }
    static String lookup(String ref,BooleanSupplier running)throws IOException{
        return hosts.get(running).get(ref);
    }
}
