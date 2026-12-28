package local.relay.voice;

import java.io.*;
import java.util.*;
import org.json.*;
import android.content.SharedPreferences;

/** Explicit portable fields only. Never serialize a preferences file or live job. */
final class StationCopy {
    final String call;
    final Map<String,String> contacts=new LinkedHashMap<>(),grids=new TreeMap<>(),estimates=new TreeMap<>(),names=new TreeMap<>();
    final Map<Integer,String> favorites=new LinkedHashMap<>();
    final Map<String,Integer> options=new TreeMap<>();
    int dmr,nxdn,selected,skipped;
    // Optional suffix leaves older setup snapshots and contact-only packets intact.
    private static final int GAIN_V1=0x47414931;
    TransferPreferences extra;
    int speaker=-1;
    final EnumMap<TxGain,Integer> gains=new EnumMap<>(TxGain.class);
    void captureGain(Main m){
        speaker=Speaker.DB[m.boost];
        for(TxGain mode:TxGain.values())gains.put(mode,Math.max(-12,mode.read(m)));
    }
    private int boostIndex()throws IOException{
        for(int i=0;i<Speaker.DB.length;i++)if(Speaker.DB[i]==speaker)return i;
        throw new IOException("Unsupported speaker boost");
    }
    void applyGain(Main m)throws IOException{
        check(!favorites.isEmpty()&&gains.size()==TxGain.values().length);
        SharedPreferences.Editor prefs=m.getSharedPreferences("audio",0).edit().putInt("boost",boostIndex());
        for(Map.Entry<TxGain,Integer> e:gains.entrySet()){
            check(TxGain.valid(e.getValue()));
            prefs.putInt(e.getKey().key(),e.getValue());
        }
        prefs.apply();
    }
    StationCopy(String call){
        if(call.isEmpty()||!SetupStep.call(call).equals(call))throw new IllegalArgumentException();
        this.call=call;
    }
    static final String[] settings={"audio/levelReceived/1","audio/lighterM17/0","audio/favoriteVoice/0/1/2",
        "tx/flashWarning/1","tx/maximum/180/90/120","appearance/size/100/112/125",
        "journal/miles/1","journal/radioMeter/1","journal/bearing/0","journal/secondsCompass/4/2/8","journal/draft/1","journal/logbookFilter/0/1/2",
        "journal/txClock/0","journal/txF/1","journal/dprs/0"};
    static void check(boolean ok)throws IOException{if(!ok)throw new IOException("Invalid device copy");}
    static boolean clean(String v){return !v.isEmpty()&&v.length()<=96&&!v.matches("(?s).*[\\p{Cc}\\p{Cf}].*");}
    void add(JSONObject o,String peer)throws Exception{
        String id=o.getString("id"),target=o.getString("target"),band=o.optString("band","");
        long time=o.getLong("time");
        check(UUID.fromString(id).toString().equals(id)&&!contacts.containsKey(id));
        check((Contact.valid(peer)||peer.matches("[0-9]{1,8}"))&&!peer.equals(call)&&clean(target)
            &&time>0&&time<=253402300799999L&&band.matches("([0-9]{1,5}(\\.[0-9]{1,4})?(M|CM|MM))?"));
        JSONObject row=new JSONObject().put("id",id).put("mine",call).put("peer",peer).put("target",target)
            .put("time",time).put("band",band).put("saved",true).put("radio",o.optBoolean("radio"));
        if(o.optBoolean("sent"))row.put("sent",true);
        else if(o.optBoolean("qrzFound"))row.put("qrzFound",true);
        else if(o.has("qrzIssue")||o.has("qrzQueue"))row.put("qrzIssue",QrzDelivery.UNKNOWN);
        contacts.put(id,row.toString());
    }
    static StationCopy capture(Journal j,String call,boolean setup,Map<Integer,String> labels,int selected)throws Exception{
        StationCopy c=new StationCopy(call);
        if(!call.equals(j.ui.station()))return c;
        SharedPreferences cache=j.ui.getSharedPreferences("globe."+call,0);
        for(Object value:j.contacts.getAll().values()){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            try{
                JSONObject o=new JSONObject(value.toString());
                if(!call.equals(o.optString("mine"))||!(o.optBoolean("saved")||o.optBoolean("sent")))continue;
                String peer=j.display(o,labels);
                c.add(o,peer);
                if(!Contact.valid(peer))continue;
                String grid=j.prefs.getString("grid."+peer,""),estimate=cache.getString("at."+peer,"");
                if(Bearing.valid(grid))c.grids.put(peer,grid);
                else if(Bearing.valid(estimate))c.estimates.put(peer,estimate);
                String name=j.preferred.get(peer);
                if(!name.isEmpty())c.names.put(peer,name);
            }catch(Exception invalid){c.skipped++;}
        }
        if(setup){
            c.captureGain(j.ui);
            c.extra=TransferPreferences.capture(j.ui,call,j.ui.phone);
            c.dmr=j.ui.p25Id();c.nxdn=j.ui.nxdnId();c.favorites.putAll(labels);
            c.selected=labels.containsKey(selected)?selected:labels.keySet().iterator().next();
            for(String spec:settings){
                String[] v=spec.split("/");
                SharedPreferences p=j.ui.getSharedPreferences(v[0],0);
                int def=Integer.parseInt(v[2]);
                c.options.put(spec,v.length==3?(p.getBoolean(v[1],def==1)?1:0):p.getInt(v[1],def));
            }
        }
        return c;
    }
    static void writeMap(DataOutputStream out,Map<String,String> map)throws IOException{
        out.writeInt(map.size());
        for(Map.Entry<String,String> e:map.entrySet()){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            out.writeUTF(e.getKey());out.writeUTF(e.getValue());
        }
    }
    byte[] encode()throws Exception{
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        DataOutputStream out=new DataOutputStream(bytes);
        out.writeUTF(call);out.writeInt(contacts.size());
        for(String row:contacts.values()){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            JSONObject o=new JSONObject(row);
            out.writeUTF(o.getString("id"));out.writeUTF(o.getString("peer"));
            out.writeUTF(o.getString("target"));out.writeUTF(o.getString("band"));
            out.writeLong(o.getLong("time"));out.writeBoolean(o.optBoolean("radio"));
            out.writeByte(o.optBoolean("sent")?1:o.optBoolean("qrzFound")?2:o.has("qrzIssue")?3:0);
            check(bytes.size()<=LocalExchange.LIMIT);
        }
        writeMap(out,grids);writeMap(out,estimates);writeMap(out,names);
        out.writeInt(favorites.size());
        if(!favorites.isEmpty()){
            out.writeInt(dmr);out.writeInt(nxdn);out.writeInt(selected);
            for(int n:favorites.keySet()){out.writeInt(n);out.writeUTF(favorites.get(n));}
            for(String spec:settings)out.writeInt(options.get(spec));
            check(extra==null||speaker>=0);
            if(speaker>=0){
                boostIndex();
                check(gains.size()==TxGain.values().length);
                out.writeInt(GAIN_V1);out.writeInt(speaker);out.writeInt(gains.size());
                for(Map.Entry<TxGain,Integer> entry:gains.entrySet()){
                    check(TxGain.valid(entry.getValue()));
                    out.writeUTF(entry.getKey().name());out.writeInt(entry.getValue());
                }
                if(extra!=null)extra.write(out);
            }
        }
        check(bytes.size()<=LocalExchange.LIMIT);
        return bytes.toByteArray();
    }
    static int count(DataInputStream in,int max)throws IOException{
        int n=in.readInt();check(n>=0&&n<=max);return n;
    }
    static StationCopy decode(byte[] bytes,String call,boolean allowSetup)throws Exception{
        check(bytes.length<=LocalExchange.LIMIT);
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes));
        check(call.equals(in.readUTF()));
        StationCopy c=new StationCopy(call);
        Set<String> peers=new HashSet<>();
        for(int n=count(in,30000);n>0;n--){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            String id=in.readUTF(),peer=in.readUTF();
            check(id.length()==36&&peer.length()<=15);
            JSONObject row=new JSONObject().put("id",id).put("target",in.readUTF()).put("band",in.readUTF())
                .put("time",in.readLong()).put("radio",in.readBoolean());
            int status=in.readUnsignedByte();check(status<=3);
            if(status==1)row.put("sent",true);
            if(status==2)row.put("qrzFound",true);
            if(status==3)row.put("qrzIssue",QrzDelivery.UNKNOWN);
            c.add(row,peer);peers.add(peer);
        }
        for(Map<String,String> map:Arrays.asList(c.grids,c.estimates,c.names)){
            for(int n=count(in,peers.size());n>0;n--){
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                String peer=in.readUTF(),value=in.readUTF();
                check(peers.contains(peer)&&Contact.valid(peer)&&!map.containsKey(peer)&&value.length()<=64);
                check(map==c.names?!value.isEmpty()&&PreferredNames.clean(value).equals(value):Bearing.valid(value));
                map.put(peer,value);
            }
        }
        int size=count(in,allowSetup?1000:0);
        if(size>0){
            c.dmr=in.readInt();c.nxdn=in.readInt();c.selected=in.readInt();
            check(c.dmr>=0&&c.dmr<0xffffff&&c.nxdn>=0&&c.nxdn<65535);
            for(int i=0;i<size;i++){
                int dest=in.readInt();String label=in.readUTF();
                check(Destination.favorite(dest)&&clean(label)&&c.favorites.put(dest,label)==null);
            }
            check(c.favorites.containsKey(c.selected));
            for(String spec:settings){
                String[] v=spec.split("/");int value=in.readInt();
                check(v.length==3?(value==0||value==1):Arrays.asList(v).subList(2,v.length).contains(""+value));
                c.options.put(spec,value);
            }
            if(in.available()>0){
                check(in.readInt()==GAIN_V1);
                c.speaker=in.readInt();c.boostIndex();
                int modes=in.readInt();check(modes==TxGain.values().length);
                for(int i=0;i<modes;i++){
                    TxGain mode;
                    try{mode=TxGain.valueOf(in.readUTF());}
                    catch(IllegalArgumentException invalid){throw new IOException("Unknown gain mode");}
                    int value=in.readInt();
                    check(TxGain.valid(value)&&c.gains.put(mode,value)==null);
                }
                if(in.available()>0)c.extra=TransferPreferences.read(in);
            }
        }
        check(in.read()==-1);
        return c;
    }
    static String key(JSONObject o){
        return StationHistory.key(o.optString("mine"),o.optString("peer"))+"\n"+o.optString("target")+"\n"+o.optLong("time")/1000+"\n"+o.optBoolean("radio");
    }
    int known,conflicts;
    void mergePlan(Map<String,?> existing)throws Exception{
        Set<String> keys=new HashSet<>();
        for(Object value:existing.values()){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            try{
                JSONObject o=new JSONObject(value.toString());
                if(o.optBoolean("saved")||o.optBoolean("sent"))keys.add(key(o));
            }catch(Exception ignored){}
        }
        Iterator<Map.Entry<String,String>> it=contacts.entrySet().iterator();
        while(it.hasNext()){
            if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
            Map.Entry<String,String> e=it.next();
            JSONObject row=new JSONObject(e.getValue());
            Object old=existing.get(e.getKey());
            if(old!=null){
                it.remove();
                try{
                    JSONObject current=new JSONObject(old.toString());
                    if((current.optBoolean("saved")||current.optBoolean("sent"))&&key(current).equals(key(row))
                        &&current.optString("band").equals(row.optString("band")))known++;
                    else conflicts++;
                }catch(Exception ex){conflicts++;}
            }else if(!keys.add(key(row))){it.remove();known++;}
        }
    }
    void applySetup(Main m)throws Exception{
        check(!favorites.isEmpty());
        JSONArray list=new JSONArray();
        for(int n:favorites.keySet())list.put(new JSONArray().put(n).put(favorites.get(n)));
        m.saveCall(call);
        SharedPreferences.Editor identity=m.getSharedPreferences("identity",0).edit();
        if(dmr>0)identity.putString("p25."+call,""+dmr);
        if(nxdn>0)identity.putString("nxdn."+call,""+nxdn);
        identity.apply();
        m.groups.prefs.edit().putString("list",list.toString()).putBoolean("dual",true).putInt("selected",selected).apply();
        for(String spec:settings){
            String[] v=spec.split("/");int value=options.get(spec);
            SharedPreferences.Editor e=m.getSharedPreferences(v[0],0).edit();
            if(v.length==3)e.putBoolean(v[1],value==1);else e.putInt(v[1],value);
            e.apply();
        }
    }
}
