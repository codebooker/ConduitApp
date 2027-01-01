package local.relay.voice;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.*;
import java.util.*;
import static local.relay.voice.StationCopy.check;

/** Versioned extension to the fixed original setup. Never accept preference keys from a peer. */
final class TransferPreferences {
    private static final int VERSION=0x50524631;
    // Keep the bit positions stable across releases.
    static final String[] FLAGS={"liveDirectory","starNames","ysfNames","m17Names","hamdb",
        "companion","listenOnly",NotificationText.SHOW,"txWeather","localGps","deviceGrid","record","transcribe","motorolaPermit",
        "motorolaSilent","phonePermit","phoneSilent","headsetPermit","headsetSilent"};
    String band,grid;
    int ptt;
    boolean auto,globe,phone,headset;
    // PRF1 bits 0..19 retain their original meanings. Bits 20 and 21
    // carry headset tones. Reserve bit 22 for the Bluetooth audio route.
    private static final int HEADSET=1<<22;
    final Map<String,Boolean> flags=new LinkedHashMap<>();
    static TransferPreferences capture(Context c,String call,boolean phone){
        TransferPreferences p=new TransferPreferences();
        SharedPreferences j=c.getSharedPreferences("journal",0);
        // Mirror one choice into the four original wire slots for older peers.
        for(int i=0;i<FLAGS.length;i++){
            String k=FLAGS[i];
            p.flags.put(k,i<4?j.getBoolean("liveDirectory",true):j.getBoolean(k,k.equals("hamdb")||k.equals(NotificationText.SHOW)));
        }
        p.band=j.getString("defaultBand",Bands.DEFAULT);
        p.grid=j.getString("homeGrid","");
        p.ptt=Controls.displayMode(c.getSharedPreferences("display",0));
        p.auto=QrzJob.enabled(c,call);
        p.globe=c.getSharedPreferences("globe."+call,0).getBoolean("lookup",false);
        p.phone=phone;
        p.headset=phone&&c.getSharedPreferences("buttons",0).getBoolean("voiceHeadset",false);
        return p;
    }
    void write(DataOutputStream out)throws IOException{
        out.writeInt(VERSION);out.writeUTF(band);out.writeUTF(grid);out.writeInt(ptt);
        int bits=(headset?HEADSET:0)|(auto?1:0)|(globe?2:0)|(phone?4:0);
        for(int i=0;i<FLAGS.length;i++)if(flags.get(FLAGS[i]))bits|=8<<i;
        out.writeInt(bits);
    }
    static TransferPreferences read(DataInputStream in)throws IOException{
        check(in.readInt()==VERSION);
        TransferPreferences p=new TransferPreferences();
        p.band=in.readUTF();p.grid=in.readUTF();p.ptt=in.readInt();
        check(Arrays.asList(Bands.OPTIONS).contains(p.band)&&p.ptt>=0&&p.ptt<=2);
        check(p.grid.isEmpty()||Bearing.valid(p.grid));
        int bits=in.readInt();check(bits>=0&&bits<(HEADSET<<1));
        p.auto=(bits&1)!=0;p.globe=(bits&2)!=0;p.phone=(bits&4)!=0;
        p.headset=(bits&HEADSET)!=0;
        check(!p.headset||p.phone);
        check(!p.auto||Qrz.hasBand(p.band));
        for(int i=0;i<FLAGS.length;i++)p.flags.put(FLAGS[i],(bits&(8<<i))!=0);
        p.flags.put("liveDirectory",(bits & 0x78)==0x78);
        return p;
    }
    boolean enabled(String key){return Boolean.TRUE.equals(flags.get(key));}
    void apply(Context c,String call,boolean matchingKey){
        SharedPreferences j=c.getSharedPreferences("journal",0);
        // Keep a receiver's pending queue intact on an identical repeat transfer.
        // Never reuse the sender's session, migrate jobs or enable a different logbook.
        boolean send=auto&&matchingKey&&QrzKey.has(c,call)&&Qrz.hasBand(band);
        if(!send||!band.equals(j.getString("defaultBand",Bands.DEFAULT)))QrzJob.disable(c);
        SharedPreferences.Editor e=j.edit().putString("defaultBand",band).putString("homeGrid",grid);
        e.putBoolean("liveDirectory",enabled("liveDirectory"));
        // Slots 1–3 are legacy per-mode aliases, never separate preferences.
        for(int i=4;i<FLAGS.length;i++)e.putBoolean(FLAGS[i],enabled(FLAGS[i]));
        e.apply();
        c.getSharedPreferences("display",0).edit().putInt("ptt",ptt).apply();
        c.getSharedPreferences("globe."+call,0).edit().putBoolean("lookup",globe).apply();
        c.getSharedPreferences("buttons",0).edit().putBoolean("phone",phone).putBoolean("voiceHeadset",headset).apply();
        if(send&&!QrzJob.enabled(c,call))QrzJob.enable(c,call);
    }
}
