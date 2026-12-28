package local.relay.voice;
import java.util.Arrays;
import java.security.GeneralSecurityException;
import javax.crypto.Cipher;
import javax.crypto.spec.*;

final class MacVault {
    private static native byte[] key(boolean create);
    static byte[] transform(byte[] value,byte[] context,boolean protect){
        byte[] raw=key(protect);
        if(raw==null)return null;
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec secret=new SecretKeySpec(raw,"AES");
            if(protect){
                cipher.init(Cipher.ENCRYPT_MODE,secret);
                cipher.updateAAD(context);
                byte[] iv=cipher.getIV(),data=cipher.doFinal(value);
                if(iv.length!=12)return null;
                byte[] result=Arrays.copyOf(iv,iv.length+data.length);
                System.arraycopy(data,0,result,iv.length,data.length);
                return result;
            }
            if(value.length<28)return null;
            cipher.init(Cipher.DECRYPT_MODE,secret,new GCMParameterSpec(128,value,0,12));
            cipher.updateAAD(context);
            return cipher.doFinal(value,12,value.length-12);
        } catch(GeneralSecurityException unavailable){return null;}
        finally{Arrays.fill(raw,(byte)0);}
    }
}
