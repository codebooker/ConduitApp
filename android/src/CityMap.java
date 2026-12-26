package local.relay.voice;

import android.content.Context;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.Locale;
import org.json.JSONObject;

// Only used by directory workers. A '~' prefix prevents a city projection
// from ever passing the station grid validator, including during export.
final class CityMap {
    private static CityMap shared;
    private final ByteBuffer data;
    private final JSONObject aliases;
    private final int offset;
    CityMap(ByteBuffer bytes)throws Exception{
        data=bytes;
        byte[] header=new byte[data.getInt()];
        data.get(header);offset=data.position();
        aliases=new JSONObject(new String(header,StandardCharsets.UTF_8));
    }
    private static synchronized CityMap load(Context context)throws Exception{
        if(shared==null){
            try(var file=context.getAssets().openFd("cities.bin");var stream=file.createInputStream()){
                shared=new CityMap(stream.getChannel().map(FileChannel.MapMode.READ_ONLY,file.getStartOffset(),file.getLength()));
            }
        }
        return shared;
    }
    static String city(Context context,JSONObject row,String field){
        if(row==null||row.isNull(field)||row.isNull("country"))return "";
        try{return load(context).find(row.optString(field),row.isNull("state")?"":row.optString("state"),row.optString("country"));}
        catch(Exception unavailable){return "";}
    }
    private static String key(String value){
        if(value.length()>100)return "";
        return Normalizer.normalize(value,Normalizer.Form.NFKD).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }
    String find(String city,String state,String country)throws Exception{
        String iso=aliases.optString(key(country)),name=key(city);
        if(iso.isEmpty()||name.isEmpty()||name.matches("unknown|none|null|private|hidden|redacted|na"))return "";
        String region=key(state);
        int admin=region.isEmpty()?0:aliases.optInt(iso+"/"+region,-1);
        if(admin<0)return "";
        byte[] hash=MessageDigest.getInstance("SHA-256").digest((iso+"/"+name).getBytes(StandardCharsets.UTF_8));
        long prefix=ByteBuffer.wrap(hash).getLong();
        int n=(data.limit()-offset)/14,low=0,high=n;
        while(low<high){
            int mid=(low+high)>>>1;
            if(Long.compareUnsigned(data.getLong(offset+14*mid),prefix)<0)low=mid+1;else high=mid;
        }
        String result="";
        for(int i=low;i<n;i++){
            int at=offset+14*i;
            if(data.getLong(at)!=prefix)break;
            if(admin!=0&&admin!=data.getChar(at+8))continue;
            if(!result.isEmpty())return "";
            result="~"+Bearing.locator((data.getChar(at+12)+0.5)/24-90,(data.getChar(at+10)+0.5)/12-180);
        }
        return result;
    }
}
