package local.relay.voice;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;
import static local.relay.voice.QuickTune.Mode.*;

// Inbound logbook keys are sealed before review. Outbound keys open after approval.
final class DeviceCopy {
    byte[] qrz,wrl,bm;
    String bmHost;
    String bmSlot(){return "radio.BRANDMEISTER."+call.replace('/','_');}
    void readBm(DataInputStream envelope)throws IOException{
        check(bm==null&&LoginInput.id(Integer.toString(dmr)));
        byte[] raw=new byte[count(envelope,1400)];
        try{
            envelope.readFully(raw);
            var in=new DataInputStream(new ByteArrayInputStream(raw));
            check(in.readInt()==dmr);
            check(call.equals(new String(in.readNBytes(count(in,32)),java.nio.charset.StandardCharsets.US_ASCII)));
            bmHost=new String(in.readNBytes(count(in,255)),java.nio.charset.StandardCharsets.US_ASCII);
            check(master(bmHost)&&in.available()>0&&in.available()<=1024);
            byte[] password=in.readAllBytes();
            try{
                java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(password));
                bm=Vault.change("pending."+bmSlot()+"."+dmr+"."+bmHost,password,true);
            }finally{Arrays.fill(password,(byte)0);}
        }finally{Arrays.fill(raw,(byte)0);}
    }
    boolean canSaveBm(Station s){
        String id=s.current==BRANDMEISTER?s.id.getText().trim():s.prefs.node(BRANDMEISTER.name()).get("id","").trim();
        String stationCall=Contacts.upper(s.call);
        return bm!=null&&(stationCall.isEmpty()||call.equals(stationCall))&&!Vault.has(bmSlot())
            &&(id.isEmpty()||id.equals(""+dmr));
    }
    void saveBm(Station station)throws Exception{
        check(call.equals(Contacts.upper(station.call))&&canSaveBm(station));
        Station s=station.current==BRANDMEISTER?station:new Station(BRANDMEISTER);
        check(call.equals(Contacts.upper(s.call))&&s.id.getText().trim().equals(""+dmr));
        String previous=s.host.getText();
        byte[] password=Vault.change("pending."+bmSlot()+"."+dmr+"."+bmHost,bm.clone(),false);
        try{
            s.host.setText(bmHost);
            s.protectLogin(new String(password,java.nio.charset.StandardCharsets.UTF_8));
            s.prefs.node(BRANDMEISTER.name()).put("host",bmHost);
        }catch(Exception ex){
            s.host.setText(previous);throw ex;
        }finally{Arrays.fill(password,(byte)0);}
    }
    String bookId,bookName;
    final String call;
    final ArrayList<JSONObject> contacts=new ArrayList<>();
    final LinkedHashMap<Integer,String> favorites=new LinkedHashMap<>();
    final Map<String,String> grids=new HashMap<>(),estimates=new HashMap<>(),names=new HashMap<>();
    boolean miles=true,meter=true,compass;
    int dmr,nxdn,selected;
    String home="";
    boolean level=true;
    DeviceCopy(String call)throws IOException{
        check(!call.isEmpty()&&SetupStep.call(call).equals(call));this.call=call;
    }
    static void check(boolean ok)throws IOException{if(!ok)throw new IOException("Invalid device setup");}
    static int count(DataInputStream in,int max)throws IOException{
        int n=in.readInt();check(n>=0&&n<=max);return n;
    }
    static int id(String text)throws IOException{
        if(text.isBlank())return 0;
        if(!text.matches("[0-9]{1,8}"))throw new IOException("Check your station IDs.");
        return Integer.parseInt(text);
    }
    static DeviceCopy capture(Conduit app,String call)throws Exception{
        var c=new DeviceCopy(call);
        var s=app.station;
        String currentId=s.id.getText().trim();
        c.dmr=id(s.current==BRANDMEISTER?currentId:s.prefs.node(BRANDMEISTER.name()).get("id",""));
        if(c.dmr==0)c.dmr=id(s.current==P25?currentId:s.prefs.node(P25.name()).get("id",""));
        c.nxdn=id(s.current==NXDN?currentId:s.prefs.node(NXDN.name()).get("id",""));
        c.level=app.level.isSelected();c.miles=app.radio.miles.isSelected();
        c.compass=app.radio.compass.isSelected();c.meter=app.radio.meter.isSelected();
        for(var row:app.contacts.list)if(call.equals(row.optString("mine"))&&row.optBoolean("saved")){
            c.contacts.add(row);
            String peer=row.getString("peer");String value=app.radio.names.get(peer,"");
            if(Contact.valid(peer)&&RadioSettings.validName(value))c.names.put(peer,value);
            if(Contact.valid(row.optString("peer"))&&Bearing.valid(row.optString("grid")))
                c.grids.putIfAbsent(peer,row.getString("grid"));
            if(Contact.valid(peer)&&Bearing.valid(row.optString("estimate")))c.estimates.put(peer,row.getString("estimate"));
            String estimate=GridLookup.saved(app,call,peer);
            if(Bearing.valid(estimate)&&estimate.length()>c.estimates.getOrDefault(peer,"").length())c.estimates.put(peer,estimate);
            String manual=app.prefs.node("callerGrids").get(peer,"");
            if(Contact.valid(peer)&&Bearing.valid(manual))c.grids.put(peer,manual);
        }
        for(int d:app.picks.values())c.favorites.put(d,app.prefs.node("syncLabels").get("d"+d,QuickTune.preview(d)));
        if(c.favorites.isEmpty())throw new IOException("Save at least one favorite before sending.");
        c.selected=c.favorites.keySet().iterator().next();
        try{int d=s.destination();if(c.favorites.containsKey(d))c.selected=d;}catch(Exception ignored){}
        return c;
    }
    byte[] encode()throws Exception{
        var bytes=new ByteArrayOutputStream();
        var out=new DataOutputStream(bytes);
        out.writeInt(0);out.writeUTF(call);out.writeInt(contacts.size());
        for(var row:contacts){
            check(call.equals(row.getString("mine")));
            for(String field:new String[]{"id","peer","target","band"})out.writeUTF(row.optString(field));
            out.writeLong(row.getLong("time"));out.writeBoolean(row.optBoolean("radio"));
            out.writeByte(row.optBoolean("sent")?1:row.optBoolean("qrzFound")?2:row.has("qrzIssue")?3:0);
            check(bytes.size()<=LocalExchange.LIMIT);
        }
        out.writeInt(grids.size());
        for(var entry:grids.entrySet()){out.writeUTF(entry.getKey());out.writeUTF(entry.getValue());}
        out.writeInt(estimates.size());
        for(var entry:estimates.entrySet()){out.writeUTF(entry.getKey());out.writeUTF(entry.getValue());}
        out.writeInt(names.size());
        for(var entry:names.entrySet()){out.writeUTF(entry.getKey());out.writeUTF(entry.getValue());}
        out.writeInt(favorites.size());out.writeInt(dmr);out.writeInt(nxdn);out.writeInt(selected);
        for(var entry:favorites.entrySet()){out.writeInt(entry.getKey());out.writeUTF(entry.getValue());}
        // Original 15 settings only. Omit optional gain, upload and phone control overrides.
        for(int n:new int[]{level?1:0,0,0,1,180,100,miles?1:0,meter?1:0,compass?1:0,4,1,0,0,1,0})out.writeInt(n);
        out.writeUTF("");
        byte[] data=bytes.toByteArray();
        java.nio.ByteBuffer.wrap(data).putInt(data.length-6);
        decode(data,call);
        return data;
    }
    static boolean master(String host){
        return host.matches("(?i)[0-9]{3,5}[.]master[.]brandmeister[.]network");
    }
    record ExportKeys(String call,boolean includeQrz,String book,String name,String bmBinding){
        ExportKeys(String call,boolean q,String book,String name){this(call,q,book,name,"");}
        private void writeBm(DataOutputStream out,byte[] setup)throws Exception{
            var station=decode(setup,call);
            String[] fields=bmBinding.split("\n",-1);
            check(fields.length==9&&fields[0].equals(BRANDMEISTER.name())&&fields[1].equals(call)
                &&master(fields[2])&&LoginInput.id(fields[3])&&fields[3].equals(""+station.dmr));
            var stored=new JSONObject(Vault.get(station.bmSlot()));
            check(bmBinding.equals(stored.getString("for")));
            byte[] password=stored.getString("secret").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            try{
                check(password.length>0&&password.length<=1024);
                out.writeUTF("dmr/bm");
                out.writeInt(12+call.length()+fields[2].length()+password.length);
                out.writeInt(station.dmr);
                out.writeInt(call.length());out.writeBytes(call);
                out.writeInt(fields[2].length());out.writeBytes(fields[2]);
                out.write(password);
            }finally{Arrays.fill(password,(byte)0);}
        }
        byte[] pack(byte[] setup)throws Exception{
            if(!includeQrz&&book.isEmpty()&&bmBinding.isEmpty())return setup;
            check(call.equals(new DataInputStream(new ByteArrayInputStream(setup,4,setup.length-4)).readUTF()));
            var buffer=new ByteArrayOutputStream(setup.length+3500){
                @Override public void close(){Arrays.fill(buf,(byte)0);}
            };
            try(var out=new DataOutputStream(buffer)){
                out.write(setup,0,setup.length-2);
                if(!bmBinding.isEmpty())writeBm(out,setup);
                if(includeQrz)write(out,false);
                if(!book.isEmpty())write(out,true);
                out.writeUTF("");check(buffer.size()<=LocalExchange.LIMIT);
                return buffer.toByteArray();
            }
        }
        private void write(DataOutputStream out,boolean league)throws Exception{
            String slot=(league?"wrl.":"qrz.")+call;
            if(league){
                check(UUID.fromString(book).toString().equals(book));
                out.writeUTF("wrl/"+book);
                out.writeUTF(StationCopy.clean(name)&&!name.contains("<")?name:"WRL logbook");
            }else out.writeUTF("qrz");
            byte[] sealed=Vault.keys.getByteArray(slot,null);check(sealed!=null);
            byte[] raw=Vault.change(slot,sealed,false);
            try{
                check(raw.length>=(league?12:1)&&raw.length<=(league?1200:512));
                for(byte b:raw)check(b>=33&&b<=126);
                out.writeInt(raw.length);out.write(raw);
            }finally{Arrays.fill(raw,(byte)0);}
        }
    }
    static DeviceCopy decode(byte[] data,String call)throws Exception{
        var c=new DeviceCopy(call);
        var envelope=new DataInputStream(new ByteArrayInputStream(data));
        int length=envelope.readInt();
        check(data.length<=LocalExchange.LIMIT&&length>0&&length<=data.length-6);
        var in=new DataInputStream(new ByteArrayInputStream(data,4,length));
        envelope.skipNBytes(length);
        check(call.equals(in.readUTF()));
        Set<String> ids=new HashSet<>(),peers=new HashSet<>();
        for(int n=count(in,30000);n>0;n--){
            String id=in.readUTF(),peer=in.readUTF(),target=in.readUTF(),band=in.readUTF();
            long time=in.readLong();int source=in.readUnsignedByte(),status=in.readUnsignedByte();
            check(UUID.fromString(id).toString().equals(id)&&ids.add(id)&&!peer.equals(call)
                &&(Contact.valid(peer)||peer.matches("[0-9]{1,8}"))&&StationCopy.clean(target)
                &&!target.contains("<")&&!target.contains(">")&&band.matches("([0-9]{1,5}(\\.[0-9]{1,4})?(M|CM|MM))?")
                &&time>0&&time<=253402300799999L&&source<2&&status<4);
            var row=new JSONObject().put("mine",call).put("peer",peer).put("id",id).put("target",target)
                .put("band",band).put("time",time).put("saved",true).put("radio",source==1);
            if(status>0)row.put(new String[]{"","sent","qrzFound","qrzIssue"}[status],true);
            c.contacts.add(row);peers.add(peer);
        }
        for(int map=0;map<3;map++){
            var seen=new HashSet<String>();
            for(int n=count(in,peers.size());n>0;n--){
                String peer=in.readUTF(),value=in.readUTF();
                check(peers.contains(peer)&&seen.add(peer)&&value.length()<=64);
                if(map==2&&Contact.valid(peer)&&RadioSettings.validName(value))c.names.put(peer,value);
                if(map<2){
                    String grid=value.toUpperCase(Locale.ROOT);
                    if(map==0)check(Bearing.valid(grid));
                    if(Bearing.valid(grid))(map==0?c.grids:c.estimates).put(peer,grid);
                }
            }
        }
        for(var row:c.contacts){
            String peer=row.getString("peer");row.put("grid",c.grids.getOrDefault(peer,""));
            if(c.estimates.containsKey(peer))row.put("estimate",c.estimates.get(peer));
        }
        int size=count(in,1000);check(size>0);
        c.dmr=count(in,0xfffffe);c.nxdn=count(in,65534);c.selected=in.readInt();
        for(int i=0;i<size;i++){
            int d=in.readInt();String name=in.readUTF();
            check(Destination.favorite(d)&&StationCopy.clean(name)&&!name.contains("<")&&c.favorites.put(d,name)==null);
        }
        check(c.favorites.containsKey(c.selected));
        c.level=count(in,1)==1;
        for(int i=1;i<15;i++)in.readInt();
        if(in.available()>0){
            check(in.readInt()==0x47414931);in.readInt();
            for(int n=count(in,64);n>0;n--){in.readUTF();in.readInt();}
            if(in.available()>0){
                check(in.readInt()==0x50524631);in.readUTF();c.home=in.readUTF();
                check(c.home.isEmpty()||Bearing.valid(c.home));in.readInt();in.readInt();
            }
        }
        check(in.available()==0);
        for(String slot;!(slot=envelope.readUTF()).isEmpty();){
            if(slot.equals("dmr/bm")){c.readBm(envelope);continue;}
            boolean league=slot.startsWith("wrl/");
            if(league){
                check(c.wrl==null);
                c.bookId=slot.substring(4);
                try{check(UUID.fromString(c.bookId).toString().equals(c.bookId));}
                catch(IllegalArgumentException bad){throw new IOException("Invalid WRL logbook");}
                c.bookName=envelope.readUTF();
                check(StationCopy.clean(c.bookName)&&!c.bookName.contains("<"));
            }else check(slot.equals("qrz")&&c.qrz==null);
            int keySize=count(envelope,league?1200:512);
            check(keySize>=(league?12:1));
            byte[] key=new byte[keySize];
            try{
                envelope.readFully(key);
                for(byte b:key)check(b>=33&&b<=126);
                byte[] sealed=Vault.change((league?"wrl.":"qrz.")+call,key,true);
                if(league)c.wrl=sealed;else c.qrz=sealed;
            }finally{Arrays.fill(key,(byte)0);}
        }
        check(envelope.available()==0);
        return c;
    }
    void saveKeys(Logbooks books,boolean acceptQrz,boolean acceptWrl)throws Exception{
        books.station();
        check(call.equals(books.call)&&books.prefs!=null);
        if(acceptQrz&&qrz!=null&&!Vault.has(books.slot(false))){
            books.disableQrz();
            Vault.keys.putByteArray(books.slot(false),qrz);
        }
        if(acceptWrl&&wrl!=null&&!Vault.has(books.slot(true))){
            books.stop();
            books.prefs.putBoolean("auto",false);
            books.prefs.remove("wrlHome");
            books.prefs.put("book",bookId);books.prefs.put("name",bookName);
            Vault.keys.putByteArray(books.slot(true),wrl);
        }
        books.reload();
    }
    void mergePlan(Contacts book){
        Set<String> keys=new HashSet<>(),ids=new HashSet<>();
        for(var row:book.list){keys.add(StationCopy.key(row));ids.add(row.optString("id"));}
        contacts.removeIf(row->ids.contains(row.getString("id"))||!keys.add(StationCopy.key(row)));
    }
    // Location maps are per station, independent of the list of new QSOs.
    // Re-syncing can restore location metadata discarded by older desktop builds.
    boolean enrich(JSONObject row){
        if(!call.equals(row.optString("mine"))||Bearing.valid(row.optString("grid")))return false;
        String peer=row.optString("peer"),grid=grids.get(peer),estimate=estimates.get(peer);
        if(grid!=null){row.put("grid",grid);return true;}
        if(estimate==null||row.optString("estimate").length()>=estimate.length())return false;
        row.put("estimate",estimate);return true;
    }
    void apply(Conduit app)throws Exception{
        var s=app.station;
        check(app.session==null&&call.equals(Contacts.upper(s.call)));
        var book=app.contacts;
        try{
            for(var row:book.list){
                var updated=new JSONObject(row.toString());
                if(enrich(updated)){
                    book.persist(updated);
                    for(String key:new String[]{"grid","estimate"})if(updated.has(key))row.put(key,updated.get(key));
                }
            }
            for(var row:contacts){
                Path path=book.folder.resolve(UUID.fromString(row.getString("id"))+".json");
                Files.writeString(path,row.put("imported",true).toString(),StandardOpenOption.CREATE_NEW);
                book.list.add(row);
            }
        }finally{book.refresh();}
        for(var entry:favorites.entrySet()){
            int d=entry.getKey();String name=QuickTune.preview(d);
            if(app.picks.containsValue(d)||app.picks.containsKey(name))continue;
            app.prefs.node("favorites").putInt("d"+d,d);
            app.prefs.node("syncLabels").put("d"+d,entry.getValue());
            app.picks.put(name,d);
        }
        app.order();app.filterFavorites(app.saved.getSelectedValue());
        for(var name:names.entrySet())if(app.radio.names.get(name.getKey(),null)==null)
            app.radio.names.put(name.getKey(),name.getValue());
        s.save();
        for(var mode:QuickTune.Mode.values()){
            int n=mode==NXDN?nxdn:mode==P25||mode==BRANDMEISTER||mode.network!=null?dmr:0;
            if(n>0&&s.prefs.node(mode.name()).get("id","").isBlank()){
                s.prefs.node(mode.name()).put("id",""+n);
                if(s.current==mode)s.id.setText(""+n);
            }
        }
        if(!home.isEmpty()&&book.globe.home.getText().isBlank())book.globe.home.setText(home);
        book.globe.focusMapped();app.desk.homeGlobe.focusMapped();app.desk.refresh();
    }
}
