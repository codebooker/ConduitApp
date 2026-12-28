package local.relay.voice;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPInputStream;

/** GeoNames city centroids for drawing only. Never supply these to grid lookup or logging. */
final class CityIndex {
    static final CompletableFuture<CityIndex> ready=CompletableFuture.supplyAsync(()->{
        try{return new CityIndex();}
        catch(IOException ex){return null;}
    });
    private final Map<String,String> countries=new HashMap<>();
    private final Map<String,Set<String>> regions=new HashMap<>();
    private final String[] rows;
    private CityIndex()throws IOException{
        var data=CityIndex.class.getResourceAsStream("/cities.dat");
        if(data==null)throw new FileNotFoundException();
        try(var in=new BufferedReader(new InputStreamReader(new GZIPInputStream(data),StandardCharsets.UTF_8))){
            var list=new ArrayList<String>();
            for(String line;(line=in.readLine())!=null;){
                if(line.startsWith("C\t")||line.startsWith("R\t")){
                    var f=line.split("\t",-1);
                    if(f[0].equals("C"))countries.put(f[1],f[2]);
                    else regions.put(f[1],new HashSet<>(Arrays.asList(f[2].split("[|]"))));
                }else list.add(line);
            }
            rows=list.toArray(String[]::new);
        }
    }
    static String key(String name){
        return Normalizer.normalize(name,Normalizer.Form.NFKD).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }
    private String find(String place){
        var parts=place.split(",\\s*",-1);
        if(parts.length<2||parts.length>3)return "";
        String country=countries.get(key(parts[parts.length-1]));
        if(country==null)return "";
        String region=parts.length==3?key(parts[1]):"";
        String city=parts[0].strip();
        String point=match(country,region,city);
        if(!point.isEmpty())return point;
        // Some directories give the municipality and prefecture together,
        // followed by the larger Japanese region (e.g. Kyoto-City Kyoto).
        if(country.equals("JP")){
            var municipal=city.split("(?i)[ -](?:city|shi)\\s+",2);
            if(municipal.length==2){
                String prefecture=key(municipal[1]);
                if(region.isEmpty()||region.equals(prefecture)||
                   Set.of("kinki","kansai").contains(region)&&
                   Set.of("kyoto","osaka","shiga","hyogo","nara","wakayama","mie").contains(prefecture))
                    return match(country,prefecture,municipal[0]);
            }
        }
        // A district may precede the city in an Indian QTH. Require the state.
        int district=city.lastIndexOf(". ");
        if(country.equals("IN")&&!region.isEmpty()&&district>0)
            return match(country,region,city.substring(district+2));
        return "";
    }
    private String match(String country,String region,String city){
        String prefix=country+"/"+key(city)+"\t";
        String result="";
        for(int i=-Arrays.binarySearch(rows,prefix)-1;i<rows.length&&rows[i].startsWith(prefix);i++){
            var f=rows[i].split("\t");
            if(!region.isEmpty()&&!region.equalsIgnoreCase(f[1])&&
                !regions.getOrDefault(country+"."+f[1],Set.of()).contains(region))continue;
            if(!result.isEmpty())return "";
            result=Bearing.locator(Double.parseDouble(f[2]),Double.parseDouble(f[3]));
        }
        return result;
    }
    private final Map<String,String> cache=new LinkedHashMap<>();
    static String projection(String place){
        var index=ready.getNow(null);
        if(index==null||place.isEmpty())return "";
        synchronized(index.cache){
            if(index.cache.size()>4096)index.cache.clear();
            return index.cache.computeIfAbsent(place,index::find);
        }
    }
}
