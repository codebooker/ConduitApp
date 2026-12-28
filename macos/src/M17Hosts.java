package local.relay.voice;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Immutable offline directory. Never infer a module or default port for a missing listing. */
final class M17Hosts {
    static final class Entry {
        final String ref,modules,host,country,name;
        final int port;
        Entry(String[] cols){
            ref=cols[0];modules=cols[1];host=cols[2];port=Integer.parseInt(cols[3]);
            country=cols[4];name=cols[5];
        }
        boolean offers(char module){return modules.indexOf(module)>=0;}
    }
    final Map<String,Entry> entries;
    M17Hosts(InputStream stream)throws IOException{
        LinkedHashMap<String,Entry> rows=new LinkedHashMap<>();
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(stream,StandardCharsets.UTF_8))){
            for(String line;(line=reader.readLine())!=null;){
                if(line.isEmpty()||line.startsWith("#"))continue;
                String[] parts=line.split("\t",-1);
                if(parts.length!=6||!parts[0].matches("M17-[A-Z0-9]{3}")||!parts[1].matches("[A-Z]{1,26}")||
                    !parts[3].matches("[1-9][0-9]{3,4}")||!parts[4].matches("[A-Z]{2}")||parts[5].isEmpty()||
                    parts[5].length()>100||!validHost(parts[2]))throw new IOException("Invalid M17 listing");
                Entry e=new Entry(parts);
                for(int i=1;i<e.modules.length();i++)if(e.modules.charAt(i-1)>=e.modules.charAt(i))
                    throw new IOException("Invalid M17 module order");
                if(e.port<1024||e.port>65535||rows.put(e.ref,e)!=null)throw new IOException("Invalid M17 endpoint");
            }
        }
        if(rows.isEmpty())throw new IOException("M17 directory unavailable");
        entries=Collections.unmodifiableMap(rows);
    }
    private static boolean validHost(String host){
        return host.length()<=253&&(XrfHosts.publicIPv4(host)||
            host.matches("([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}"));
    }
    Entry lookup(String ref,char module)throws IOException{
        Entry e=entries.get(ref);
        if(e==null)throw new IOException("Reflector not in the M17 directory");
        if(!e.offers(module))throw new IOException("Choose a listed module for "+ref);
        return e;
    }
}
