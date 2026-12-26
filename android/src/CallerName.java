package local.relay.voice;

import java.util.Locale;

/** A match belongs to the exact lookup key. Never substitute a full name or nickname. */
final class CallerName {
    private static final java.util.regex.Pattern GIVEN_NAME=java.util.regex.Pattern.compile("[\\p{L}][\\p{L}\\p{M} ’'.-]*");
    private static final java.util.regex.Pattern PLACEHOLDER=java.util.regex.Pattern.compile("(?i)unknown|anonymous|private|hidden|redacted|null|none|n[.]a[.]?|test");
    private static final java.util.regex.Pattern SPACES=java.util.regex.Pattern.compile(" +");
    // Replay can refer to an earlier caller. Never redirect a log action
    // or change its timestamp just because the speaker on screen changed.
    static final class Display {
        final String call,id;
        final boolean star;
        Display(String call,String id,boolean star){
            this.call=call;this.star=star;this.id=star?"":id;
        }
        boolean matches(String recent,String number,boolean reflector){
            if(star!=reflector||call.isEmpty()||!call.equals(recent))return false;
            return star||id.equals(number);
        }
        String first(java.util.Map<String,CallerName> matches,boolean directory,boolean starEnabled){
            if(!directory||star&&!starEnabled)return "";
            CallerName entry=matches.get(star?call:id);
            return entry==null?"":entry.firstFor(call);
        }
        boolean label(String status,boolean replay){
            String prefix=replay?"Replay  •  ":"Receiving  •  ";
            return !call.isEmpty()&&(status.equals(prefix+call)||!id.isEmpty()&&status.equals(prefix+id));
        }
    }
    static boolean byCall(String target){
        return Destination.ysf(target)||Destination.star(target)||Destination.m17(target);
    }
    static boolean allowed(String target,boolean dstar,boolean m17){
        return Destination.m17(target)?m17:Destination.star(target)&&dstar;
    }
    static String heard(Heard.Entry row,java.util.Map<String,CallerName> names,boolean enabled,boolean starEnabled){
        if(!enabled)return row.call;
        boolean star=byCall(row.target);
        String first="";
        for(String id:row.ids.split(" ")){
            String candidate=new Display(row.call,id,star).first(names,true,starEnabled);
            if(candidate.isEmpty())continue;
            if(!first.isEmpty()&&!first.equalsIgnoreCase(candidate))return row.call;
            first=candidate;
        }
        return first.isEmpty()?row.call:row.call+"  ·  "+first;
    }
    String city="";
    final String key;
    final boolean byCall;
    private String call="",first="";
    private boolean ambiguous,conflict;
    CallerName(String key){this.key=key;byCall=!LoginInput.id(key);}
    static String clean(String value){
        String s=SPACES.matcher(value.trim()).replaceAll(" ");
        if(s.length()>32||!GIVEN_NAME.matcher(s).matches()
            ||PLACEHOLDER.matcher(s).matches())return "";
        return s;
    }
    void add(String id,String callsign,String given){
        String candidate=callsign.trim().toUpperCase(Locale.ROOT);
        if(!Contact.valid(candidate)||!key.equals(byCall?candidate:id))return;
        if(!call.isEmpty()&&!call.equals(candidate))ambiguous=true;
        call=candidate;
        String value=clean(given);
        if(!first.isEmpty()&&!value.isEmpty()&&!value.equalsIgnoreCase(first))conflict=true;
        if(!value.isEmpty())first=value;
    }
    String call(){return ambiguous?"":call;}
    String firstFor(String current){
        return conflict||current.isEmpty()||!current.equals(call())?"":first;
    }
}
