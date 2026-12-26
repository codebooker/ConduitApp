package local.relay.voice;
import android.content.*;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/** One authenticated record. The saved secret is never sent to an edited hostname. */
final class Login {
    final String alias;
    private final Destination.Network network;
    private static final String provider="AndroidKeyStore";
    private final SharedPreferences store;
    Login(Context app){this(app,false);}
    Login(Context app,boolean tgif){
        this(app,tgif?Destination.Network.TGIF_NET:Destination.Network.BM);
    }
    Login(Context app,Destination.Network network){
        this.network=network;alias="relay."+network.key+".login.v1";
        store=app.getSharedPreferences(network==Destination.Network.BM?"station":network.key+"Station",0);
    }
    static final class StationMismatch extends GeneralSecurityException {
        StationMismatch(Destination.Network network){
            super("Different call sign • Settings → DMR networks → "+network.label+" → Replace login");
        }
    }
    String hint(String current){
        String saved=identity();
        if(saved.isEmpty())return "Cannot read login · Replace it";
        return LoginInput.sameStation(saved,current)?"Login saved":"Different call sign · Review login";
    }
    String record(){return store.getString("sealed","");}
    boolean present(){return store.contains("sealed");}
    private static KeyStore keys()throws Exception{
        KeyStore ks=KeyStore.getInstance(provider);ks.load(null);return ks;
    }
    private SecretKey key(boolean create)throws Exception{return loadKey(alias,create);}
    static SecretKey loadKey(String alias,boolean create)throws Exception{
        KeyStore ks=keys();
        if(ks.containsAlias(alias))return (SecretKey)ks.getKey(alias,null);
        if(!create)throw new GeneralSecurityException();
        KeyGenerator g=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,provider);
        g.init(new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT|KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build());
        return g.generateKey();
    }
    String seal(String call,int id,String host,byte[] password)throws Exception{
        byte[] c=call.getBytes(StandardCharsets.US_ASCII),h=host.getBytes(StandardCharsets.US_ASCII);
        byte[] plain=ByteBuffer.allocate(12+c.length+h.length+password.length)
            .putInt(id).putInt(c.length).put(c).putInt(h.length).put(h).put(password).array();
        try{
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,key(true));
            byte[] iv=cipher.getIV(),encrypted=cipher.doFinal(plain);
            if(iv.length!=12)throw new GeneralSecurityException();
            return Base64.encodeToString(ByteBuffer.allocate(12+encrypted.length).put(iv).put(encrypted).array(),Base64.NO_WRAP);
        }finally{Arrays.fill(plain,(byte)0);}
    }
    boolean save(String sealed){return store.edit().putString("sealed",sealed).commit();}
    void connect(Main ui)throws Exception{connect(ui,false);}
    void connect(Main ui,boolean echo)throws Exception{connect(ui,echo,ui.groups.dmr());}
    // Non-secret fields for the protected login screen. Do not retain the key.
    static final class Profile {
        final String call,endpoint,id,suffix;
        Profile(String call,String endpoint,int number,boolean homebrew){
            this.call=call;this.endpoint=endpoint;
            String digits=Integer.toString(number);
            id=homebrew?digits.substring(0,7):digits;
            suffix=homebrew?digits.substring(7):"";
        }
    }
    // Read only when opening setup or connecting. An explicit per-call P25
    // choice wins. Never borrow a different station's ID or a hotspot suffix.
    static int radioId(Context app,String station){
        if(station.isEmpty())return 0;
        int chosen=P25.parseId(app.getSharedPreferences("identity",0).getString("p25."+station,""));
        if(chosen!=0)return chosen;
        int candidate=0;
        for(Destination.Network network:Destination.Network.values()){
            Profile p=new Login(app,network).profile();
            if(p==null||!LoginInput.sameStation(p.call,station)||!LoginInput.id(p.id))continue;
            int next=Integer.parseInt(p.id);
            if(candidate!=0&&candidate!=next)return 0;
            candidate=next;
        }
        return candidate;
    }
    static String suggestedDmr(Context app,String station){
        String id=Integer.toString(radioId(app,station));
        return LoginInput.id(id)?id:"";
    }
    Profile profile(){
        if(!present())return null;
        try{return read(null,false,0);}catch(Exception e){return null;}
    }
    String identity(){
        Profile saved=profile();
        return saved==null?"":saved.call;
    }
    void connect(Main ui,boolean echo,int tg)throws Exception{read(ui,echo,tg);}
    private interface Opened {void accept(String call,int id,String host,byte[] secret);}
    Master reopen(String station,String expected,int tg,Master.Listener events)throws Exception{
        if(expected==null||expected.isEmpty()||!expected.equals(record())||!Destination.valid(tg)||
                Destination.network(tg)!=network)throw new GeneralSecurityException();
        Master[] client=new Master[1];
        read(null,false,tg,expected,(call,id,host,secret)->{
            if(!LoginInput.sameStation(call,station))throw new IllegalArgumentException();
            boolean custom=Destination.homebrew(tg);
            client[0]=new Master(call,id,custom?LoginInput.endpointHost(host):host,
                custom?LoginInput.endpointPort(host):54006,tg,secret,events);
        });
        return client[0];
    }
    private Profile read(Main ui,boolean echo,int tg)throws Exception{
        return read(ui,echo,tg,record(),null);
    }
    private Profile read(Main ui,boolean echo,int tg,String sealed,Opened opened)throws Exception{
        byte[] blob=Base64.decode(sealed,Base64.NO_WRAP);
        Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE,key(false),new GCMParameterSpec(128,blob,0,12));
        byte[] plain=cipher.doFinal(blob,12,blob.length-12);
        byte[] secret=null;
        try{
            ByteBuffer b=ByteBuffer.wrap(plain);int id=b.getInt();
            byte[] c=new byte[b.getInt()];b.get(c);
            byte[] h=new byte[b.getInt()];b.get(h);
            secret=new byte[b.remaining()];b.get(secret);
            String original=new String(c,StandardCharsets.US_ASCII);
            String host=new String(h,StandardCharsets.US_ASCII);
            boolean homebrew=network!=Destination.Network.BM;
            if(homebrew?(id<100000000||id>999999999||!LoginInput.endpoint(host)):
                    (id<1000000||id>9999999||!LoginInput.host(host)))throw new GeneralSecurityException();
            if(network==Destination.Network.TGIF_NET&&!Tgif.HOST.equals(host))throw new GeneralSecurityException();
            if(opened!=null)opened.accept(original,id,host,secret);
            if(ui!=null){
                if(!LoginInput.sameStation(original,ui.station()))throw new StationMismatch(network);
                if(!Destination.valid(tg)||Destination.network(tg)!=network)throw new GeneralSecurityException();
                if(homebrew&&echo)throw new GeneralSecurityException();
                ui.join(original,id,host,tg,secret,false,echo,null,sealed);
            }
            return new Profile(original,host,id,homebrew);
        }finally{Arrays.fill(plain,(byte)0);if(secret!=null)Arrays.fill(secret,(byte)0);}
    }
    void forget()throws Exception{
        keys().deleteEntry(alias);
        if(!store.edit().clear().commit())throw new java.io.IOException();
    }
}
