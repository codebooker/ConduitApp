package local.relay.voice;
import java.nio.charset.StandardCharsets;
final class LogExport {
    static final int CSV=0,ADIF=1,LOTW=2;
    static boolean unchanged(java.util.Set<String> seen,String id,String expected,Object stored){
        return !id.isEmpty()&&seen.add(id)&&expected.equals(stored);
    }
    static String header(int type){
        return type==CSV?"Date UTC,Time UTC,Station,Contact,Mode,Submode,Destination,Band,Source,QRZ upload\r\n":
            "Relay log\r\n<ADIF_VER:5>3.1.7<PROGRAMID:5>Relay<EOH>\r\n";
    }
    static String cell(String s){
        if(s.matches("(?s)^\\s*[=+@-].*"))s="'"+s;
        return "\""+s.replace("\"","\"\"")+"\"";
    }
    static String row(int type,String mine,String peer,String target,long time,String band,boolean radio,boolean sent){
        return row(type,mine,peer,target,time,band,radio,status(sent,false,false,false));
    }
    static String status(boolean sent,boolean marked,boolean queued,boolean issue){
        if(sent)return "Uploaded";
        if(marked)return "Marked in QRZ by operator";
        if(queued)return "Queued";
        if(issue)return "Check QRZ";
        return "No upload recorded";
    }
    static String row(int type,String mine,String peer,String target,long time,String band,boolean radio,String status){
        if(type==CSV){
            String[] fields={Contact.utc(time,"yyyy-MM-dd"),Contact.utc(time,"HH:mm:ss"),mine,peer,"DIGITALVOICE",
                Destination.mode(target),target,band,radio?"Radio companion":"Relay",status};
            for(int i=0;i<fields.length;i++)fields[i]=cell(fields[i]);
            return String.join(",",fields)+"\r\n";
        }
        if(type==LOTW&&band.isEmpty())return "";
        if(target.isEmpty()||target.indexOf('<')>=0||target.indexOf('>')>=0)return "";
        try{return Contact.adif(mine,peer,target,time,band,radio)+"\r\n";}
        catch(IllegalArgumentException e){return "";}
    }

    static final class Entry {
        final String mine,peer,target,band,note;
        final long time;
        final boolean radio;
        Entry(String mine,String peer,String target,long time,String band,boolean radio,String note){
            this.mine=mine;this.peer=peer;this.target=target;this.time=time;
            this.band=band;this.radio=radio;this.note=note;
        }
    }
    static final class Batch {
        final java.util.List<Entry> exported=new java.util.ArrayList<>(),skipped=new java.util.ArrayList<>();
        final int type;
        int drafts,missingBand,invalid,included,withoutBand,client;
        private final StringBuilder text;
        Batch(int type){
            if(type<CSV||type>LOTW)throw new IllegalArgumentException();
            this.type=type;text=new StringBuilder(header(type));
        }
        void add(boolean saved,String mine,String peer,String target,long time,String band,boolean radio,String status){
            String reason="",line="";
            if(!saved){drafts++;reason="Draft";}
            else if(time<=0){invalid++;reason="Missing or invalid date";}
            else if(type==LOTW&&band.isEmpty()){missingBand++;reason="No RF band";}
            else{
                line=row(type,mine,peer,target,time,band,radio,status);
                if(line.isEmpty()){
                    invalid++;
                    if(!Contact.valid(mine))reason="Check your station call sign";
                    else if(Destination.nxdn(target)&&peer.matches("[0-9]+"))reason="Replace the NXDN ID with a call sign";
                    else if(!Destination.star(target)&&LoginInput.id(peer))reason=Destination.p25(target)?"Replace the P25 ID with a call sign":"Replace the DMR ID with a call sign";
                    else if(!Contact.valid(peer))reason="Check the other station’s call sign";
                    else if(mine.equals(peer))reason="Both call signs are the same";
                    else if(target.isEmpty()||target.indexOf('<')>=0||target.indexOf('>')>=0)reason="Check the destination";
                    else reason="Check the radio band";
                }
            }
            if(!reason.isEmpty()){
                skipped.add(new Entry(mine,peer,target,time,band,radio,reason));return;
            }
            exported.add(new Entry(mine,peer,target,time,band,radio,type==CSV?status:""));
            included++;text.append(line);
            if(band.isEmpty())withoutBand++;
            if(!radio)client++;
        }
        byte[] data(){return text.toString().getBytes(StandardCharsets.UTF_8);}
    }
}
