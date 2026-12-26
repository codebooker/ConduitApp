package local.relay.voice;

/** Captures one matched press/release. Persistence requires a separate user action. */
final class KeyCapture {
    String id="",label="";
    boolean reviewing;
    int device;
    String binding="";
    // Runtime IDs change after reconnect. Only persist a digest of the Android descriptor.
    static String fingerprint(String descriptor){
        if(descriptor==null||descriptor.isEmpty())return "";
        try{
            byte[] digest=java.security.MessageDigest.getInstance("SHA-256")
                .digest(descriptor.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.Base64.getEncoder().encodeToString(digest);
        }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static boolean accepts(String saved,String descriptor){
        return saved.isEmpty()||saved.equals(fingerprint(descriptor));
    }
    void event(String code,String name,boolean down,boolean cancelled,int repeat){
        event(code,name,down,cancelled,repeat,-1,"");
    }
    void event(String code,String name,boolean down,boolean cancelled,int repeat,int source,String descriptor){
        if(reviewing||code.isEmpty()||(!id.isEmpty()&&device!=source))return;
        if(cancelled){if(id.equals(code))clear();return;}
        if(down){
            if(repeat==0&&id.isEmpty()){id=code;label=name;device=source;binding=fingerprint(descriptor);}
        }else if(id.equals(code)){
            if(binding.equals(fingerprint(descriptor)))reviewing=true;
            else clear();
        }
    }
    static String display(String raw){
        int split=raw.indexOf(" / ");
        if(split<0)return raw;
        String name=raw.substring(0,split),scan=raw.substring(split+3);
        if(name.equals("UNKNOWN"))return "Device key "+scan;
        if(name.matches("[0-9]+"))return "Key "+name;
        if(name.contains("_")){
            String words=name.replace('_',' ').toLowerCase(java.util.Locale.US);
            return Character.toUpperCase(words.charAt(0))+words.substring(1);
        }
        return name;
    }
    void clear(){id=label=binding="";device=-1;reviewing=false;}
}
