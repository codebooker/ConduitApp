package local.relay.voice;

import java.io.IOException;
import java.util.*;
import java.util.prefs.Preferences;
import static java.nio.charset.StandardCharsets.UTF_8;

final class Vault {
    private static native byte[] transform(byte[] value,byte[] context,boolean protect);
    static byte[] change(String slot,byte[] data,boolean protect)throws IOException{
        try{
            byte[] result=transform(data,("Conduit/"+slot).getBytes(UTF_8),protect);
            if(result==null)throw new IOException("Windows could not access this saved key. Check your account.");
            return result;
        }finally{Arrays.fill(data,(byte)0);}
    }
    static final Preferences keys=Conduit.profile.node("protected");
    static boolean has(String slot){return keys.get(slot,null)!=null;}
    static void forget(String slot){keys.remove(slot);}
    static void save(String slot,String value)throws IOException{
        if(value.isBlank()||value.length()>1200)throw new IOException("Check the key length.");
        keys.putByteArray(slot,change(slot,value.getBytes(UTF_8),true));
    }
    static String get(String slot)throws IOException{
        byte[] block=keys.getByteArray(slot,null);
        if(block==null)throw new IOException("Set up your logbook key first.");
        byte[] raw=change(slot,block,false);
        try{return new String(raw,UTF_8);}finally{Arrays.fill(raw,(byte)0);}
    }
}
