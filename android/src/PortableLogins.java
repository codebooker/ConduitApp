package local.relay.voice;

import android.content.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.*;

/** One station only. No remote preference names, device keys or upload settings. */
final class PortableLogins {
    private static final int MAX=128;
    private static void check(boolean ok)throws IOException{if(!ok)throw new IOException();}
    private static String encode(byte[] x){return Base64.getEncoder().encodeToString(x);}
    private static byte[] decode(String x){return Base64.getDecoder().decode(x);}
    private static final class Slot {
        final Context c;
        final String call,id;
        String label,alias,aad,key,prefix="",sealed;
        SharedPreferences prefs;
        Login login;
        Destination.Network network;
        QrzKey.Sealed qrz;
        int node;
        String book,bookName;
        Slot(Context context,String station,String type)throws IOException{
            c=context;call=station;id=type;aad=call;
            for(Destination.Network n:Destination.Network.values())if(id.equals("dmr/"+n.key)){
                network=n;login=new Login(c,n);alias=login.alias;label=n.label;aad=null;return;
            }
            if(id.equals("echo")){
                prefs=EchoSetup.prefs(c);alias=EchoSetup.ALIAS;key=call;label="EchoLink";
            }else if(id.equals("portal")){
                prefs=AslPortal.prefs(c);alias=AslPortal.ALIAS;key="login."+call;label="AllStarLink portal";
            }else if(id.matches("node/[1-9][0-9]{3,6}")){
                prefs=NodeRegistry.prefs(c);alias=NodeRegistry.ALIAS;key="node."+call;
                prefix=id.substring(5)+":";aad=call+":"+id.substring(5);label="AllStarLink node "+id.substring(5);
            }else if(id.matches("iax/-1[0-9]{7}")){
                node=Integer.parseInt(id.substring(4));check(Destination.iax(node));
                prefs=IaxSetup.prefs(c);alias=IaxSetup.ALIAS;aad=key=IaxSetup.key(call,node);label=Destination.target(node);
            }else if(id.startsWith("wrl/")){
                book=id.substring(4);check(UUID.fromString(book).toString().equals(book));
                prefs=WrlSync.prefs(c);alias=WrlSync.STORAGE_ALIAS;key="sealed";aad=call+"/"+book;
                label="World Radio League";
            }else if(id.equals("qrz")){
                prefs=QrzKey.prefs(c);alias=QrzKey.ALIAS;key=call+".data";label="QRZ Logbook";
            }else throw new IOException();
        }
        boolean exists(){return login!=null?login.present():prefs.contains(key);}
        Cipher cipher(int mode,byte[] blob)throws Exception{
            Cipher a=Cipher.getInstance("AES/GCM/NoPadding");
            if(mode==Cipher.ENCRYPT_MODE)a.init(mode,Login.loadKey(alias,true));
            else a.init(mode,Login.loadKey(alias,false),new GCMParameterSpec(128,blob,0,12));
            check(a.getIV().length==12);
            if(aad!=null)a.updateAAD(aad.getBytes(UTF_8));
            return a;
        }
        byte[] open()throws Exception{
            String value=login!=null?login.record():prefs.getString(key,"");
            check(value.startsWith(prefix));
            byte[] blob=decode(value.substring(prefix.length()));
            if(id.equals("qrz")){
                byte[] iv=decode(QrzKey.revision(c,call));check(iv.length==12);
                blob=ByteBuffer.allocate(blob.length+12).put(iv).put(blob).array();
            }
            check(blob.length>28&&blob.length<=4124);
            return cipher(Cipher.DECRYPT_MODE,blob).doFinal(blob,12,blob.length-12);
        }
        String field(ByteBuffer b,int max)throws IOException{
            check(b.remaining()>=4);
            int n=b.getInt();check(n>0&&n<=max&&n<=b.remaining());
            byte[] v=new byte[n];b.get(v);return new String(v,US_ASCII);
        }
        void stage(byte[] raw)throws Exception{
            if(login!=null){
                check(raw.length>=4);
                ByteBuffer b=ByteBuffer.wrap(raw);int number=b.getInt();check(field(b,call.length()).equals(call));
                String host=field(b,LoginInput.MAX_ENDPOINT);
                check(network==Destination.Network.BM?number>=1000000&&number<=9999999&&LoginInput.host(host):
                    number>=100000000&&number<=999999999&&LoginInput.endpoint(host));
                check(network!=Destination.Network.TGIF_NET||Tgif.HOST.equals(host));
                check(b.remaining()>0&&b.remaining()<=1024);
                label+=" · "+host;
            }else if(node!=0){
                DataInputStream in=new DataInputStream(new ByteArrayInputStream(raw));
                IaxNode parsed=new IaxNode(node,in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF());
                check(in.available()>0&&in.available()<=255);label+=" · "+parsed.endpoint();
            }else if(book!=null){
                check(raw.length>=12&&raw.length<=1200);
                for(byte value:raw)check(value>=33&&value<=126);
                label+=" · "+bookName+" · Automatic sync on";
            }else if(id.equals("echo")){
                try(EchoAccount account=EchoAccount.decode(raw)){check(account!=null);}
            }else check(raw.length<=512);
            Cipher a=cipher(Cipher.ENCRYPT_MODE,null);
            byte[] encrypted=a.doFinal(raw);
            if(id.equals("qrz"))qrz=new QrzKey.Sealed(encode(a.getIV()),encode(encrypted));
            else sealed=prefix+encode(ByteBuffer.allocate(12+encrypted.length).put(a.getIV()).put(encrypted).array());
        }
        void install()throws Exception{
            if(exists())return;
            if(book!=null){
                synchronized(WrlSync.class){
                    if(exists())return;
                    check(prefs.edit().clear().putString("session",UUID.randomUUID().toString())
                        .putString("call",call).putString("book",book).putString("name",bookName)
                        .putString("sealed",sealed).commit());
                }
                WrlJob.schedule(c,false);return;
            }
            if(id.equals("portal"))AslPortal.client(prefs);
            if(qrz!=null)check(QrzKey.install(c,call,qrz));
            else if(login!=null)check(login.save(sealed));
            else check(prefs.edit().putString(key,sealed).commit());
        }
    }
    static byte[] pack(Context c,String call,byte[] setup)throws Exception{
        return pack(c,call,setup,false,true,false);
    }
    static byte[] windows(Context c,String call,byte[] setup,boolean includeBooks)throws Exception{
        return windows(c,call,setup,includeBooks,false);
    }
    static byte[] windows(Context c,String call,byte[] setup,boolean includeBooks,boolean bm)throws Exception{
        return includeBooks||bm?pack(c,call,setup,true,includeBooks,bm):SetupChannel.windowsPacket(setup);
    }
    private static byte[] pack(Context c,String call,byte[] setup,boolean desktop,boolean includeBooks,boolean bm)throws Exception{
        check(Contact.valid(call));
        List<String> types=new ArrayList<>();
        if(!desktop)types.addAll(Arrays.asList("echo","portal"));
        if(includeBooks)types.add("qrz");
        if(desktop&&bm){
            check(call.equals(new Login(c,Destination.Network.BM).identity()));
            types.add("dmr/bm");
        }
        SharedPreferences wrl=WrlSync.prefs(c);
        if(includeBooks&&call.equals(wrl.getString("call",""))&&wrl.contains("sealed"))types.add("wrl/"+wrl.getString("book",""));
        if(!desktop){
            for(Destination.Network n:Destination.Network.values())
                if(call.equals(new Login(c,n).identity()))types.add("dmr/"+n.key);
            String number=NodeRegistry.number(NodeRegistry.record(c,call));
            if(!number.isEmpty())types.add("node/"+number);
            for(String k:IaxSetup.prefs(c).getAll().keySet())if(k.startsWith(call+".-"))types.add("iax/"+k.substring(call.length()+1));
        }
        check(types.size()<=MAX);
        // Fixed capacity prevents abandoned copies of plaintext during buffer growth.
        ByteArrayOutputStream buf=new ByteArrayOutputStream(setup.length+4+MAX*4200+1024){
            @Override public void close(){Arrays.fill(buf,(byte)0);}
        };
        try(DataOutputStream out=new DataOutputStream(buf)){
            out.writeInt(setup.length);out.write(setup);
            for(String id:types){
                Slot s=new Slot(c,call,id);
                if(!s.exists()){check(!desktop||!id.equals("dmr/bm"));continue;}
                check(id.length()<=80);
                out.writeUTF(id);
                if(s.book!=null){
                    String name=wrl.getString("name","");
                    out.writeUTF(StationCopy.clean(name)?name:"WRL logbook");
                }
                byte[] raw=s.open();
                try{out.writeInt(raw.length);out.write(raw);}
                finally{Arrays.fill(raw,(byte)0);}
            }
            out.writeUTF("");check(buf.size()<=LocalExchange.LIMIT);return buf.toByteArray();
        }
    }
    final List<String> labels=new ArrayList<>();
    private final List<Slot> missing=new ArrayList<>();
    int kept;
    private String expectedQrzRevision;
    boolean matchingQrz(Context c,String call){
        return expectedQrzRevision!=null&&expectedQrzRevision.equals(QrzKey.revision(c,call));
    }
    boolean offersQrz(){
        return expectedQrzRevision!=null||missing.stream().anyMatch(s->s.qrz!=null);
    }
    byte[] unpack(Context c,String call,byte[] data)throws Exception{
        try{
            check(Contact.valid(call)&&data.length<=LocalExchange.LIMIT);
            DataInputStream in=new DataInputStream(new ByteArrayInputStream(data));
            int n=in.readInt();check(n>0&&n<=in.available());
            byte[] setup=new byte[n];in.readFully(setup);
            Set<String> seen=new HashSet<>();
            for(String id=in.readUTF();!id.isEmpty();id=in.readUTF()){
                check(id.length()<=80&&seen.size()<MAX&&seen.add(id.startsWith("node/")?"node":id.startsWith("wrl/")?"wrl":id));
                Slot s=new Slot(c,call,id);
                if(s.book!=null){
                    s.bookName=in.readUTF();check(StationCopy.clean(s.bookName));
                }
                int len=in.readInt();check(len>0&&len<=4096&&len<=in.available());
                if(s.exists()){
                    kept++;
                    if(!id.equals("qrz")){check(in.skipBytes(len)==len);continue;}
                    String revision=QrzKey.revision(c,call);
                    byte[] incoming=new byte[len],existing=null;
                    try{
                        in.readFully(incoming);existing=s.open();
                        if(java.security.MessageDigest.isEqual(existing,incoming))expectedQrzRevision=revision;
                    }finally{
                        Arrays.fill(incoming,(byte)0);
                        if(existing!=null)Arrays.fill(existing,(byte)0);
                    }
                    continue;
                }
                byte[] raw=new byte[len];
                try{in.readFully(raw);s.stage(raw);}finally{Arrays.fill(raw,(byte)0);}
                missing.add(s);labels.add(s.label);
            }
            check(in.available()==0);return setup;
        }finally{Arrays.fill(data,(byte)0);}
    }
    void install()throws Exception{
        for(Slot s:missing){
            s.install();
            if(s.qrz!=null)expectedQrzRevision=s.qrz.iv;
        }
    }
}
