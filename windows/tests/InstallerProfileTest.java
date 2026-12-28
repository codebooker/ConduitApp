package local.relay.voice;

import java.nio.file.*;
import java.util.*;
import java.util.prefs.Preferences;
import static java.nio.charset.StandardCharsets.UTF_8;

/** A synthetic Windows account profile, never the operator's station. */
public final class InstallerProfileTest {
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!InstallerProfileTest.class.desiredAssertionStatus())
            throw new IllegalStateException("Installer fixture requires an isolated profile");
        System.loadLibrary("relay");
        var marker=Path.of(args[1],"profile.txt");
        var current=Conduit.profile;
        try{
            if(args[0].equals("seed")){
                current.put("call","N0ABC");
                current.putBoolean("listenOnly",true);
                current.put("installerFixture",args[2]);
                Vault.save("fixture","synthetic-"+args[2]);
                current.flush();
                Files.writeString(marker,current.name(),StandardOpenOption.CREATE_NEW);
                return;
            }
            String name=Files.readString(marker);
            assert name.matches("Conduit-layout-[0-9a-f-]{36}")&&Preferences.userRoot().nodeExists(name);
            var original=Preferences.userRoot().node(name);
            assert args[2].equals(original.get("installerFixture",""));
            if(args[0].equals("cleanup")){original.removeNode();return;}
            assert original.get("call","").equals("N0ABC")&&original.getBoolean("listenOnly",false);
            var bytes=original.node("protected").getByteArray("fixture",null);
            assert bytes!=null&&!Arrays.equals(bytes,("synthetic-"+args[2]).getBytes(UTF_8));
            assert new String(Vault.change("fixture",bytes,false),UTF_8).equals("synthetic-"+args[2]);
            System.out.println("PASS isolated station preferences and DPAPI credential");
        }finally{
            if(!args[0].equals("seed")||!Files.exists(marker))current.removeNode();
        }
    }
}
