package local.relay.voice;
import android.content.*;
import android.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import static java.nio.charset.StandardCharsets.UTF_8;

final class QrzKey {
    static final String ALIAS="relay.qrz.v1";
    static SharedPreferences prefs(Context m){return m.getSharedPreferences("qrzkeys",0);}
    static boolean has(Context m,String call){return prefs(m).contains(call+".data");}
    static String revision(Context m,String call){return prefs(m).getString(call+".iv","");}
    static final class Sealed {
        final String iv,data;
        Sealed(String iv,String data){this.iv=iv;this.data=data;}
    }
    static Sealed seal(Context m,String call,String key)throws Exception{
        if(!Contact.valid(call)||key.trim().isEmpty())throw new IllegalArgumentException();
        Cipher aes=Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.ENCRYPT_MODE,Login.loadKey(ALIAS,true));aes.updateAAD(call.getBytes(UTF_8));
        String sealed=Base64.encodeToString(aes.doFinal(key.getBytes(UTF_8)),Base64.NO_WRAP);
        return new Sealed(Base64.encodeToString(aes.getIV(),Base64.NO_WRAP),sealed);
    }
    static boolean install(Context m,String call,Sealed value){
        QrzJob.disable(m);
        return prefs(m).edit().putString(call+".iv",value.iv).putString(call+".data",value.data).commit();
    }
    static String read(Context m,String call)throws Exception{
        SharedPreferences p=prefs(m);
        if(!has(m,call))return "";
        Cipher aes=Cipher.getInstance("AES/GCM/NoPadding");
        aes.init(Cipher.DECRYPT_MODE,Login.loadKey(ALIAS,false),new GCMParameterSpec(128,Base64.decode(p.getString(call+".iv",""),0)));
        aes.updateAAD(call.getBytes(UTF_8));
        return new String(aes.doFinal(Base64.decode(p.getString(call+".data",""),0)),UTF_8);
    }
    static void forget(Context m,String call){QrzJob.disable(m);prefs(m).edit().remove(call+".data").remove(call+".iv").apply();}
}
