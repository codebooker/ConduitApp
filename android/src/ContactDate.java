package local.relay.voice;

import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Extract one calendar day before matching the rest of a contact search as free text. */
final class ContactDate {
    private static final Pattern DATE=Pattern.compile(
        "(?i)(?<!\\S)(?:(\\d{4})-(\\d{1,2})-(\\d{1,2})|"
        +"(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|"
        +"sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)\\s+(\\d{1,2})(?:,?\\s+(\\d{4}))?,?)(?!\\S)");
    private final int month,day,year;
    final String[] terms;
    ContactDate(String query){
        Matcher match=DATE.matcher(query);
        if(!match.find()){
            month=day=year=-2;
        }else{
            if(match.group(1)!=null){
                year=Integer.parseInt(match.group(1));month=Integer.parseInt(match.group(2));day=Integer.parseInt(match.group(3));
            }else{
                String prefix=match.group(4).substring(0,3);
                int value=0;
                for(Month m:Month.values())if(m.getDisplayName(TextStyle.SHORT,Locale.US).equalsIgnoreCase(prefix))value=m.getValue();
                month=value;day=Integer.parseInt(match.group(5));year=match.group(6)==null?-1:Integer.parseInt(match.group(6));
            }
            // Multiple date filters cannot describe the same single-day selection.
            query=match.replaceFirst(" ");
            if(DATE.matcher(query).find()){terms=new String[0];invalid=true;return;}
        }
        invalid=false;terms=Archive.contactTerms(query);
    }
    private final boolean invalid;
    boolean selected(){return month!=-2;}
    boolean marks(LocalDate date){
        if(date==null)return !selected();
        return selected()&&!invalid&&(year==-1||year==date.getYear())
            &&month==date.getMonthValue()&&day==date.getDayOfMonth();
    }
    static String withoutDate(String text){
        return DATE.matcher(text).replaceAll(" ").trim().replaceAll("\\s+"," ");
    }
    static String select(String text,LocalDate date){
        String rest=withoutDate(text);
        return date==null?rest:date.toString()+(rest.isEmpty()?"":" "+rest);
    }
    static final class Days {
        final java.util.Map<LocalDate,Integer> counts=new java.util.TreeMap<>(java.util.Collections.reverseOrder());
        int total;
        void add(long millis){
            total++;
            if(millis>0)counts.merge(LocalDate.ofEpochDay(millis/86400000L),1,Integer::sum);
        }
    }
    boolean includes(long millis){
        return !selected()||millis>0&&marks(LocalDate.ofEpochDay(millis/86400000L));
    }
}
