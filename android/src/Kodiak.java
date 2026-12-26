package local.relay.voice;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** PMMN4096 R01.00.08. Only accept complete CR-delimited frames for this model and session. */
final class Kodiak {
    private final StringBuilder data=new StringBuilder();
    private boolean invalid;
    boolean initialized;
    // An intact release field is enough to revoke a hold. Only a complete,
    // validated frame can clear the physical latch for another press.
    static final String CANCEL="cancel",TRUNCATED="truncated";
    private static final Pattern FIELD=Pattern.compile("[A-Z]{2}=[a-zA-Z0-9_.-]+");
    private static final String UP="ET=103";
    private static final int AFTER_UP=-2;
    private int match;
    private boolean release;
    private long started,startedGeneration;
    boolean partial(){return invalid||data.length()>0;}
    long startedAt(){return started;}
    static final class Frame {
        final String code;
        final long receivedAt,generation;
        Frame(String code,long at,long generation){this.code=code;receivedAt=at;this.generation=generation;}
    }
    void read(byte[] input,long now,long generation,Consumer<Frame> receive) {
        for(byte b:input){
            if((b==10 || b==0) && data.length()==0)continue;
            if(!partial()){started=now;startedGeneration=generation;}
            // Match raw bytes even beyond the frame buffer limit. Never join
            // characters across a corrupt byte or match a field value suffix.
            if(b==13||b==';'){
                if(initialized&&match==UP.length())release=true;
                // A delimiter can cut the release field short and clear the
                // normal partial-frame watchdog. Only revoke, never rearm.
                else if(initialized&&match>0)receive.accept(new Frame(TRUNCATED,started,startedGeneration));
                match=0;
            }else if(match==UP.length()||match==AFTER_UP){
                // A lost separator can join ET=103 to any following field.
                // A second '=' rules out a longer numeric event (ET=1030).
                // Stop immediately even if the rest of the frame never arrives.
                if(b=='='){
                    if(initialized)receive.accept(new Frame(TRUNCATED,started,startedGeneration));
                    match=-1;
                }else match=AFTER_UP;
            }else if(match>=0&&b==UP.charAt(match))match++;
            else match=-1;
            if(b==13){
                if(!invalid && data.length()>0)frame(data.toString(),code->{
                    if("103".equals(code))release=false;
                    receive.accept(new Frame(code,started,startedGeneration));
                });
                if(release)receive.accept(new Frame(CANCEL,started,startedGeneration));
                release=false;
                data.setLength(0);invalid=false;
            }else if(b<32||b>126||data.length()>=256){
                // A damaged event may be the only release we receive. CR
                // clears the fragment timer, so revoke once at the first
                // invalid byte. Only a later valid up may rearm the key.
                if(initialized&&!invalid)receive.accept(new Frame(TRUNCATED,started,startedGeneration));
                invalid=true;
            }else{
                data.append((char)b);
            }
        }
        if(release){
            receive.accept(new Frame(CANCEL,started,startedGeneration));
            release=false;
        }
    }
    // One lost byte can leave a syntactically valid two-digit type,
    // or join the release to a neighboring session field. Match whole
    // fields only. An unrelated value ending in ET=103 is not a release.
    private static boolean damagedUp(String field){
        // Printable corruption can close a frame normally and disarm
        // the fragment watchdog. A single substitution must not turn
        // another numeric event or a valid metadata key into a release.
        int n=field.length();
        if(n==UP.length()){
            int mismatch=-1;
            for(int i=0;i<n;i++)if(field.charAt(i)!=UP.charAt(i)){
                if(mismatch>=0)return false;
                mismatch=i;
            }
            if(mismatch<0)return false;
            char c=field.charAt(mismatch);
            if(mismatch<2)return c<'A'||c>'Z';
            return mismatch==2||c<'0'||c>'9';
        }
        // A stray byte anywhere in the up field can otherwise leave the
        // microphone keyed until the transmit limit. Revoke only. A longer
        // numeric type is a distinct event, even if it contains 103.
        if(n==UP.length()+1){
            int extra=0;
            while(extra<UP.length()&&field.charAt(extra)==UP.charAt(extra))extra++;
            char c=field.charAt(extra);
            if(extra>=3&&c>='0'&&c<='9')return false;
            return field.regionMatches(extra+1,UP,extra,UP.length()-extra);
        }
        if(n==11&&field.endsWith(UP))return field.startsWith("VI=2")||field.startsWith("SI=1");
        switch(field){
            case "T=103":case "E=103":case "ET103":
            case "ET=03":case "ET=13":
            case "VI=2ET=103":case "SI=1ET=103":
                return true;
            default:return false;
        }
    }
    private void frame(String s,Consumer<String> receive){
        String[] parts=s.split(";");
        if(initialized)for(String part:parts)if(damagedUp(part)){
            receive.accept(TRUNCATED);
            return;
        }
        if(!s.endsWith(";"))return;
        Map<String,String> fields=new HashMap<>();
        for(String part:parts){
            if(!FIELD.matcher(part).matches())return;
            if(fields.put(part.substring(0,2),part.substring(3))!=null)return;
        }
        String type=fields.get("ET");
        if(type==null || !"2".equals(fields.get("VI")) || !"1".equals(fields.get("SI")))return;
        if(type.equals("100")){
            if(!"PMMN4096".equals(fields.get("MN"))||!"3".equals(fields.get("AT"))||
                !fields.containsKey("FC")||!fields.containsKey("FR")||fields.containsKey("TI"))return;
            initialized=true;
            receive.accept("100");
        }else if(initialized && Arrays.asList("102","103","116","117").contains(type))receive.accept(type);
    }
    static final String ACK="EA=100;VI=2;SI=1;SC=0;CV=1;\r";
}
