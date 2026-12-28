package local.relay.voice;

import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.prefs.Preferences;
import javax.swing.*;
import org.json.JSONObject;
import static local.relay.voice.QuickTune.Mode.BRANDMEISTER;

public class BrandMeisterSyncTest {
    static final String CALL="N0ABC",HOST="3103.master.brandmeister.network",ID="1234567";
    static final String SLOT="radio.BRANDMEISTER."+CALL,SECRET="fixture-ä-123";
    static void rejected(byte[] packet)throws Exception{
        try{DeviceCopy.decode(packet,CALL);throw new AssertionError("Invalid sync accepted");}
        catch(IOException expected){}
    }
    static void restart(String name)throws Exception{
        if(!name.matches("Conduit-layout-[a-f0-9-]{36}"))throw new AssertionError();
        var old=Preferences.userRoot().node(name);
        var p=Conduit.profile;
        p.put("call",old.get("call",""));
        for(String key:old.node("BRANDMEISTER").keys())
            p.node("BRANDMEISTER").put(key,old.node("BRANDMEISTER").get(key,""));
        p.node("bindings").put(SLOT,old.node("bindings").get(SLOT,""));
        Vault.keys.putByteArray(SLOT,old.node("protected").getByteArray(SLOT,null));
        var s=new Station(BRANDMEISTER);
        assert s.savedLogin()&&s.host.getText().equals(HOST)&&s.id.getText().equals(ID)&&s.secret.getPassword().length==0;
        assert new JSONObject(Vault.get(SLOT)).getString("secret").equals(SECRET);
        var app=new Conduit();
        try{
            var link=s.create(new Session(app,true,BRANDMEISTER));link.discardUnstarted();
            s.host.setText("3102.master.brandmeister.network");assert !s.savedLogin();
            s.host.setText(HOST);s.id.setText("7654321");assert !s.savedLogin();
            s.id.setText(ID);s.call.setText("N1ABC");assert !s.savedLogin();
        }finally{app.dispose();}
    }
    static void test()throws Exception{
        var app=new Conduit();var s=app.station;
        s.mode.setSelectedIndex(BRANDMEISTER.ordinal());s.call.setText(CALL);
        s.host.setText(HOST);s.id.setText(ID);s.protectLogin(SECRET);s.save();assert s.savedLogin();
        String binding=s.binding(),book=UUID.randomUUID().toString();
        Vault.save("qrz."+CALL,"TEST-QRZ-12345");Vault.save("wrl."+CALL,"TEST-WRL-12345");
        byte[] base=DeviceSyncTest.sample(),packet=null;
        for(boolean bm:new boolean[]{false,true})for(boolean keys:new boolean[]{false,true}){
            var export=new DeviceCopy.ExportKeys(CALL,keys,keys?book:"","Fixture",bm?binding:"");
            byte[] bytes=export.pack(base);
            var decoded=DeviceCopy.decode(bytes,CALL);
            assert (decoded.bm!=null)==bm&&(decoded.qrz!=null)==keys&&(decoded.wrl!=null)==keys;
            for(boolean send:new boolean[]{false,true})DeviceSyncTest.exchange(send,false,false,false,bytes);
            if(bm&&!keys)packet=bytes;
        }
        assert packet!=null;
        try{new DeviceCopy.ExportKeys(CALL,false,"","",binding.replace(HOST,"3102.master.brandmeister.network")).pack(base);throw new AssertionError();}
        catch(IOException expected){}
        for(boolean send:new boolean[]{false,true})DeviceSyncTest.exchange(send,false,true,false,packet);
        int offset=base.length-2;
        byte[] duplicate=Arrays.copyOf(packet,packet.length+packet.length-base.length);
        System.arraycopy(packet,offset,duplicate,packet.length-2,packet.length-offset);
        rejected(duplicate);
        for(int index:new int[]{offset+8,offset+12,offset+20,offset+20+CALL.length()+4,packet.length-3}){
            byte[] bad=packet.clone();bad[index]=(byte)0xff;rejected(bad);
        }
        var c=DeviceCopy.decode(packet,CALL);
        assert !c.canSaveBm(s);
        Vault.forget(SLOT);s.prefs.node("bindings").remove(SLOT);
        s.id.setText("7654321");assert !c.canSaveBm(s);
        s.id.setText("");s.host.setText("3102.master.brandmeister.network");s.save();
        var cancelled=DeviceCopy.decode(packet,CALL);
        if(Boolean.getBoolean("conduit.reviewTest")){
            var review=new DeviceSync(app);review.call=CALL;review.review(cancelled);
            review.validate();
            assert review.savedBm().isEmpty();
            ((JButton)review.buttons.getComponent(1)).doClick(0);
            assert review.stopped&&app.contacts.list.isEmpty()&&s.id.getText().isEmpty()&&!Vault.has(SLOT);
        }
        assert cancelled.canSaveBm(s)&&!Vault.has(SLOT)&&s.id.getText().isEmpty();
        assert !Arrays.equals(c.bm,SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        s.mode.setSelectedIndex(QuickTune.Mode.M17.ordinal());
        boolean listen=s.listen.isSelected();
        if(Boolean.getBoolean("conduit.reviewTest")){
            var review=new DeviceSync(app);review.call=CALL;review.review(c);
            review.validate();((JButton)review.buttons.getComponent(0)).doClick(0);
            assert review.stopped&&review.note.getText().startsWith("Setup saved");
            assert review.savedBm().equals(binding);
            review.dispose();
        }else{c.mergePlan(app.contacts);c.apply(app);c.saveBm(s);}
        assert !c.canSaveBm(s)&&s.listen.isSelected()==listen&&s.current==QuickTune.Mode.M17;
        assert new Station(BRANDMEISTER).savedLogin();
        try{c.saveBm(s);throw new AssertionError();}catch(IOException expected){}
        Conduit.profile.flush();
        var child=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java.exe").toString(),
            "-ea","-Dconduit.layoutTest=true","-Djava.library.path="+System.getProperty("java.library.path"),
            "-cp",System.getProperty("java.class.path"),BrandMeisterSyncTest.class.getName(),Conduit.profile.name()).inheritIO().start();
        if(!child.waitFor(30,java.util.concurrent.TimeUnit.SECONDS)||child.exitValue()!=0)throw new AssertionError("Restart failed");
        app.dispose();
        System.out.println("PASS encrypted BrandMeister and logbook combinations, cancel, malformed packets, duplicates, DPAPI restart and binding changes");
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!BrandMeisterSyncTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        try{
            SwingUtilities.invokeAndWait(()->{try{
                if(args.length==0)test();else restart(args[0]);
                Conduit.profile.removeNode();System.exit(0);
            }catch(Exception ex){throw new RuntimeException(ex);}});
        }catch(Throwable failure){failure.printStackTrace();System.exit(1);}
    }
}
