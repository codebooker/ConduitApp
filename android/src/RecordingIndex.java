package local.relay.voice;

import java.io.File;
import java.util.Locale;

/** Read-only totals for indexed PCM files. Never modifies or enumerates unrelated files. */
final class RecordingIndex {
    static final long RESERVE=160000000;
    int entries,missing,pinned,transcribed,edited,kept;
    long bytes,millis;
    static File path(File folder,String name){
        if(name==null||!name.matches("[a-zA-Z0-9_-]{1,96}[.]pcm"))return null;
        return new File(folder,name);
    }
    static long size(File folder,String name,int hz){
        File f=path(folder,name);
        if(f==null||!f.isFile()||(hz!=8000&&hz!=16000))return 0;
        long length=f.length();
        // A clip is limited to 180 seconds plus its last partial write.
        return length>0&&length%2==0&&length<=hz*362L?length:0;
    }
    void add(File folder,String name,int hz,boolean pin,String original,String correction){
        add(folder,name,hz,pin,original,correction,false);
    }
    void add(File folder,String name,int hz,boolean pin,String original,String correction,boolean removed){
        entries++;
        if(pin)pinned++;
        if(!text(original,correction).isEmpty())transcribed++;
        if(!correction.trim().isEmpty())edited++;
        long length=size(folder,name,hz);
        if(length==0){if(removed&&!text(original,correction).isEmpty())kept++;else missing++;return;}
        bytes+=length;millis+=length*500L/hz;
    }
    static String text(String original,String correction){
        return correction.trim().isEmpty()?original.trim():correction.trim();
    }
    static String capacity(long bytes){
        if(bytes<1024)return bytes+" B";
        if(bytes<1048576)return String.format(Locale.US,"%.1f KiB",bytes/1024.);
        if(bytes<1073741824L)return String.format(Locale.US,"%.1f MiB",bytes/1048576.);
        return String.format(Locale.US,"%.2f GiB",bytes/1073741824.);
    }
    String duration(){
        long seconds=millis/1000;
        if(millis>0&&seconds==0)return "<1 s";
        return seconds>=3600?String.format(Locale.US,"%d h %02d min %02d s",seconds/3600,seconds/60%60,seconds%60):
            String.format(Locale.US,"%d min %02d s",seconds/60,seconds%60);
    }
    static boolean onDay(java.time.LocalDate day,long millis){
        return day==null||millis>0&&millis/86400000L==day.toEpochDay();
    }
    static String filters(java.time.LocalDate day,Filter filter,boolean pins){
        java.util.StringJoiner parts=new java.util.StringJoiner(" · ");
        if(day!=null)parts.add(day+" UTC");
        if(filter!=Filter.ALL)parts.add(filter.label);
        if(pins)parts.add("Pinned");
        return parts.length()==0?Filter.ALL.label:parts.toString();
    }
    enum Filter {
        ALL("All recordings"),TEXT("With transcript"),EMPTY("Without transcript"),EDITED("Edited text"),KEPT("Text only"),MISSING("Audio unavailable");
        final String label;
        Filter(String label){this.label=label;}
        boolean accepts(String original,String correction,boolean available){
            return accepts(original,correction,available,false);
        }
        boolean accepts(String original,String correction,boolean available,boolean removed){
            switch(this){
                case TEXT:return !text(original,correction).isEmpty();
                case EMPTY:return text(original,correction).isEmpty();
                case EDITED:return !correction.trim().isEmpty();
                case KEPT:return removed&&!available&&!text(original,correction).isEmpty();
                case MISSING:return !available&&!removed;
                default:return true;
            }
        }
    }
}
