package local.relay.voice;

import android.app.Dialog;
import android.hardware.biometrics.BiometricPrompt;
import android.content.*;
import android.graphics.*;
import android.net.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

final class DeviceSync extends Dialog {
    // Fixed stage names only. Never log QR contents, addresses, identities or rows.
    final Main m;
    final Journal j;
    final ScrollView scroll;
    final LinearLayout body;
    final Button finish;
    final Handler handler=new Handler(Looper.getMainLooper());
    final ExecutorService io=Executors.newSingleThreadExecutor();
    LocalExchange active;
    boolean asking,granted;
    Future<?> task;
    // Legacy Android lacks phone audio callbacks. Only sample during an
    // active scan or exchange, never schedule a wakeup while idle.
    final Runnable monitor=new Runnable(){
        public void run(){
            if(!isShowing()||!m.visible||m.calls.modeNotifications())return;
            if(active==null&&(m.scanner==null||m.scanner.sync!=DeviceSync.this))return;
            if(!m.calls.blocked())handler.postDelayed(this,1000);
        }
    };
    void monitorLegacy(){
        handler.removeCallbacks(monitor);
        if(!m.calls.modeNotifications())handler.postDelayed(monitor,1000);
    }
    boolean ready(){
        if(!isShowing()||!m.visible||m.deviceSync!=this)return false;
        if(!m.calls.pressBlocked())return true;
        j.toast(m.calls.reason());return false;
    }
    DeviceSync(Main main){
        super(main,android.R.style.Theme_Material_NoActionBar);
        m=main;j=m.journal;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);ScreenInsets.apply(root);
        LinearLayout bar=m.box(true);bar.setPadding(d(12),d(4),d(12),d(4));
        Button done=m.button("Done",m.card,m.mint);done.setOnClickListener(v->dismiss());
        bar.addView(done);bar.addView(m.label("Device sync",21,m.white),new LinearLayout.LayoutParams(0,-2,1));
        root.addView(bar);
        scroll=new ScrollView(m);body=m.box(false);body.setPadding(d(18),d(12),d(18),d(28));
        scroll.addView(body);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        finish=m.button("Finish transfer",m.mint,m.base);finish.setMinHeight(d(52));
        LinearLayout.LayoutParams footer=new LinearLayout.LayoutParams(-1,-2);
        footer.setMargins(d(18),d(6),d(18),d(10));root.addView(finish,footer);setContentView(root);
    }
    @Override public void dismiss(){
        asking=granted=false;
        cancelSession();
        io.shutdownNow();
        if(m.deviceSync==this)m.deviceSync=null;
        super.dismiss();
    }
    int d(int n){return m.dp(n);}
    void add(View v){
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=d(12);body.addView(v,p);
    }
    void text(String s,boolean title){
        TextView t=m.label(s,title?21:16,title?m.white:m.muted);t.setGravity(Gravity.START);
        if(title)t.setTypeface(Typeface.DEFAULT_BOLD);t.setLineSpacing(d(2),1);add(t);
    }
    void action(String label,Runnable run){
        Button button=m.button(label,m.card,m.mint);button.setMinHeight(d(50));
        button.setOnClickListener(v->run.run());add(button);
    }
    void page(String title,String note){
        finish.setVisibility(View.GONE);finish.setOnClickListener(null);
        body.removeAllViews();scroll.scrollTo(0,0);text(title,true);text(note,false);
    }
    void open(){
        if(m.calls.active){j.toast(m.calls.reason());return;}
        if(m.master!=null||m.held||m.switching||m.dial.active||m.diagnostic){j.toast("Disconnect before syncing devices.");return;}
        m.deviceSync=this;home();show();android.util.Log.i("ConduitSync","Device sync open");
    }
    private boolean acceptGain;
    private boolean toPC;
    private boolean includeBooks,includeBM;
    private SetupChannel.Scan pc;
    void home(){
        toPC=false;pc=null;includeBooks=false;includeBM=false;
        page("Set up another device","Connect both of your devices to the same private Wi-Fi. Keep Conduit open on both.");
        if(m.guide!=null){
            text("On your original device, open Settings → Tools → Device sync. Choose Send to another device and unlock to show the QR code.",false);
        }else if(!m.station().isEmpty()){
            action("Send to another device",()->{
                toPC=false;
                page("Copy "+m.station()+" to your other device?","Includes saved logins, contacts, radio IDs, favorites, home grid and preferences including QRZ automatic uploads. Your original device stays unchanged.");
                text("Use only your own devices. Unlock this phone, scan the code on your other phone and compare the six digits before sending.",false);
                action("Unlock and show QR",this::unlock);
                action("Cancel",this::home);
            });
            action("Send to Mac or Windows",()->{toPC=true;scan();});
        }
        action("Receive from another device",()->{toPC=false;scan();});
        text("On your Mac or PC, choose Receive from phone or Send to phone. Scan the code here.",false);
        text("On the new device, scan the QR code and review the transfer before saving. Recordings, transcripts, hardware buttons and Android permissions stay on each device.",false);
    }
    static final int VERIFY_OWNER=6843;
    void verified(CancellationSignal pending,boolean ok){
        if(auth!=pending||pending==null)return;
        auth=null;
        if(!ok){error("Unlock canceled or unavailable. Start again with a fresh code.");return;}
        authorizedUntil=SystemClock.elapsedRealtime()+5000;
        if(m.visible)resumed();
    }
    CancellationSignal auth;
    long authorizedUntil;
    void unlock(){
        if(!ready()||auth!=null)return;
        if(!m.getSystemService(android.app.KeyguardManager.class).isDeviceSecure()){
            error("Set an Android screen lock before sending your setup.");return;
        }
        String title=toPC?"Send setup to computer":"Transfer Conduit logins";
        CancellationSignal pending=auth=new CancellationSignal();
        try{
            if(Build.VERSION.SDK_INT<30){
                Intent confirm=m.getSystemService(android.app.KeyguardManager.class)
                    .createConfirmDeviceCredentialIntent(title,"Unlock to set up your other device");
                if(confirm==null){verified(pending,false);return;}
                m.startActivityForResult(confirm,VERIFY_OWNER);
                return;
            }
            BiometricPrompt.Builder b=new BiometricPrompt.Builder(m).setTitle(title);
            b.setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG|
                android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            b.build().authenticate(pending,m.getMainExecutor(),new BiometricPrompt.AuthenticationCallback(){
                public void onAuthenticationError(int code,CharSequence message){
                    verified(pending,false);
                }
                public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result){
                    verified(pending,true);
                }
            });
        }catch(Exception e){error("Android could not verify your screen lock.");}
    }
    void stopped(){if(auth==null)interrupt();}
    void compare(LocalExchange link,boolean sender,String digits,String linkCall)throws Exception{
        CountDownLatch agreed=new CountDownLatch(1);
        m.runOnUiThread(()->{
            if(active!=link||!ready())return;
            page("Compare both screens",sender?"Send only if your receiving device shows this exact number.":"Check the number on the sending device before approving there.");
            text(digits,true);
            if(sender)action(toPC?((includeBooks||includeBM)?"Numbers match · Send setup and logins":"Numbers match · Send setup"):"Numbers match · Send logins",()->{
                if(active!=link||!ready())return;
                if(toPC&&!linkCall.equals(m.station())){error("Station changed. Start again.");return;}
                page("Sending setup","Keep both screens open.");agreed.countDown();
            });
            action("Cancel",()->{cancelSession();home();});
        });
        if(sender&&!agreed.await(80,TimeUnit.SECONDS))throw new java.io.IOException();
    }
    void scan(){
        if(!ready()||asking)return;
        if(m.checkSelfPermission(android.Manifest.permission.CAMERA)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            asking=true;m.requestPermissions(new String[]{android.Manifest.permission.CAMERA},483);
        }else camera();
    }
    void permissionResult(boolean ok){
        if(!asking||!isShowing())return;
        asking=false;
        if(!ok){error("Allow camera access to scan the other device.");return;}
        granted=true;
        if(m.visible)resumed();
    }
    void resumed(){
        if(authorizedUntil!=0){
            long limit=authorizedUntil;authorizedUntil=0;
            if(SystemClock.elapsedRealtime()>limit||!ready()){error("Unlock expired. Try again with both devices ready.");return;}
            try{
                if(toPC){
                    if(pc==null||!pc.call.equals(m.station()))throw new IllegalStateException();
                    start(pc.ticket,pc.call,pc.channel);
                }else start(null,m.station(),new SetupChannel(null));
            }
            catch(Exception e){error("Could not start a private transfer.");}
            return;
        }
        if(!granted)return;
        granted=false;
        camera();
    }
    void camera(){
        if(!ready()||m.scanner!=null)return;
        m.scanner=new PairScanner(this);m.scanner.show();monitorLegacy();android.util.Log.i("ConduitSync","Camera requested");
    }
    void scanned(String code){
        if(!ready())return;
        try{
            if(!code.startsWith(toPC?"CONDUIT3:":"CONDUIT2:")){
                error("Check the transfer direction and scan a fresh Device sync code.");return;
            }
            SetupChannel.Scan scan=new SetupChannel.Scan(code,toPC);
            String call=scan.call;
            if(!m.station().isEmpty()&&!call.equals(m.station())){
                error("This code belongs to a different call sign. Check both station profiles.");return;
            }
            android.util.Log.i("ConduitSync","Code accepted");
            if(toPC){
                if(!call.equals(m.station()))throw new IllegalArgumentException();
                pc=scan;
                page("Send "+call+" to your computer?","Send contacts, grids, favorites and radio IDs. Include the password only if Device sync on your computer lists BrandMeister. Match all six digits.");
                CheckBox bm=new CheckBox(m);
                bm.setText("Include BrandMeister hotspot password");bm.setTextColor(m.white);bm.setTextSize(16);
                bm.setMinHeight(d(48));add(bm);
                CheckBox keys=new CheckBox(m);
                keys.setText("Include QRZ and WRL keys");keys.setTextColor(m.white);keys.setTextSize(16);
                keys.setMinHeight(d(48));add(keys);
                action("Unlock and compare",()->{includeBM=bm.isChecked();includeBooks=keys.isChecked();unlock();});
                action("Cancel",this::home);return;
            }
            page("Receive setup for "+call+"?","Compare the six digits on both devices before sending. You can review the transfer before saving.");
            action("Compare numbers",()->start(scan.ticket,call,scan.channel));action("Cancel",this::home);
        }catch(Exception e){error("Use a fresh code from Device sync.");}
    }
    void pause(){if(!asking&&auth==null)interrupt();}
    void interrupt(){
        asking=granted=false;
        if(m.scanner!=null&&m.scanner.sync==this)m.scanner.dismiss();
        cancelSession();
        if(isShowing())home();
    }
    void cancelSession(){
        authorizedUntil=0;pc=null;
        if(auth!=null){CancellationSignal pending=auth;auth=null;pending.cancel();}
        handler.removeCallbacksAndMessages(null);
        if(active!=null){active.close();active=null;}
        if(task!=null)task.cancel(true);task=null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    void error(String reason){cancelSession();page("Transfer stopped",reason);action("Try again",this::home);}
    void qr(String code,int count)throws Exception{
        com.google.zxing.common.BitMatrix bits=new MultiFormatWriter().encode(code,BarcodeFormat.QR_CODE,600,600);
        Bitmap bitmap=Bitmap.createBitmap(600,600,Bitmap.Config.RGB_565);
        int[] rgb=new int[360000];
        for(int i=0;i<rgb.length;i++)rgb[i]=bits.get(i%600,i/600)?Color.BLACK:Color.WHITE;
        bitmap.setPixels(rgb,0,600,0,0,600,600);
        android.util.Log.i("ConduitSync","Code ready");
        page("Scan on your other device",count+" saved contacts  ·  "+m.station()+"\nThis private code expires in two minutes.");
        ImageView image=new ImageView(m);image.setImageBitmap(bitmap);image.setAdjustViewBounds(true);
        image.setMaxHeight(d(300));image.setContentDescription("Temporary Conduit device code");add(image);
        action("Cancel",()->{cancelSession();home();});
    }
    static boolean sameSubnet(LinkAddress address,InetAddress other){
        int n=address.getPrefixLength();
        if(n<1||n>32)return false;
        int a=java.nio.ByteBuffer.wrap(address.getAddress().getAddress()).getInt();
        int b=java.nio.ByteBuffer.wrap(other.getAddress()).getInt();
        return (a>>>(32-n))==(b>>>(32-n));
    }
    private void start(LocalExchange.Ticket ticket,String call,SetupChannel channel){
        boolean host=ticket==null, sender=host||toPC;
        boolean sendBooks=toPC&&includeBooks,sendBM=toPC&&includeBM;
        if(!ready()||active!=null)return;
        if(ticket==null)android.util.Log.i("ConduitSync","Preparing host");else android.util.Log.i("ConduitSync","Preparing scanner");
        page("Preparing transfer","Keep both devices on this Wi-Fi network.");
        LocalExchange link=new LocalExchange();active=link;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        handler.postDelayed(()->{if(active==link)error("Code expired. Show a new code and scan again.");},120000);
        Map<Integer,String> labels=new LinkedHashMap<>();
        for(int n:m.groups.numbers)labels.put(n,m.groups.name(n));
        int selected=m.groups.selected;
        monitorLegacy();
        task=io.submit(()->{
            String failure="Join the same private Wi-Fi network. Guest networks may block transfers.";
            try{
                ConnectivityManager cm=m.getSystemService(ConnectivityManager.class);
                Network wifi=null;
                NetworkCapabilities current=cm.getNetworkCapabilities(cm.getActiveNetwork());
                if(current!=null&&current.hasTransport(NetworkCapabilities.TRANSPORT_VPN))throw new java.io.IOException();
                for(Network network:cm.getAllNetworks()){
                    NetworkCapabilities caps=cm.getNetworkCapabilities(network);
                    if(caps!=null&&caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)&&!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)){
                        wifi=network;break;
                    }
                }
                if(wifi==null)throw new java.io.IOException();
                InetAddress ip=null;
                for(LinkAddress address:cm.getLinkProperties(wifi).getLinkAddresses())
                    if(address.getAddress() instanceof Inet4Address&&address.getAddress().isSiteLocalAddress()){if(ticket==null||sameSubnet(address,ticket.address)){
                        ip=address.getAddress();break;
                    }}
                if(ip==null||ticket!=null&&ip.equals(ticket.address))throw new java.io.IOException();
                failure="Could not prepare the logbook. Check the entries and the 4 MiB transfer limit.";
                StationCopy mine=StationCopy.capture(j,call,sender,labels,selected);
                if(sender&&!host){
                    failure="Save a favorite and check your station before sending to your computer.";
                    if(mine.favorites.isEmpty())throw new java.io.IOException();
                    if(sendBM){
                        failure="Check the saved BrandMeister login for this call sign.";
                        Login.Profile profile=new Login(m,Destination.Network.BM).profile();
                        if(profile==null||!call.equals(profile.call))throw new java.io.IOException();
                        mine.dmr=Integer.parseInt(profile.id);
                    }
                    if(mine.extra!=null)mine.extra.auto=false;
                }
                byte[] data=mine.encode();
                StationCopy.decode(data,call,sender);
                failure="Check the same Wi-Fi network and call sign, then scan a fresh code.";
                byte[] incoming;
                PortableLogins accounts=new PortableLogins();
                failure="Private transfer stopped. Check both devices, stored logins and Wi-Fi, then use a fresh code.";
                LocalExchange.Ticket target=host?link.listen(ip):ticket;
                if(host)m.runOnUiThread(()->{if(active==link)try{
                    qr(target.code().replace("CONDUIT1:","CONDUIT2:")+":"+channel.fingerprint()+":"+call,mine.contacts.size());
                }catch(Exception e){error("Could not show code.");}});
                try(Socket socket=host?link.acceptPeer():wifi.getSocketFactory().createSocket()){
                    if(!host){link.track(socket);socket.connect(new InetSocketAddress(target.address,target.port),5000);}
                    byte[] result=channel.move(socket,host,sender,target.secret,call,digits->compare(link,sender,digits,call),
                        ()->host?PortableLogins.pack(m,call,data):PortableLogins.windows(m,call,data,sendBooks,sendBM));
                    if(sender){
                        m.runOnUiThread(()->{if(active==link){
                            cancelSession();page("Setup sent","Review and save on the receiving device.");action("Close",this::dismiss);
                        }});return;
                    }
                    incoming=accounts.unpack(m,call,result);
                }
                android.util.Log.i("ConduitSync","Encrypted exchange complete");
                failure="This copy could not be read. Check that both devices have the latest Conduit.";
                StationCopy plan=StationCopy.decode(incoming,call,ticket!=null);
                int revision=j.revision;
                plan.mergePlan(j.contacts.getAll());
                m.runOnUiThread(()->{if(active==link){cancelSession();preview(plan,revision,mine.skipped,accounts);}});
            }catch(Exception ex){
                if(ex instanceof java.net.SocketTimeoutException)android.util.Log.i("ConduitSync","Network timeout");
                else if(ex instanceof java.net.ConnectException)android.util.Log.i("ConduitSync","Peer unavailable");
                else if(ex instanceof java.security.GeneralSecurityException)android.util.Log.i("ConduitSync","Authentication failed");
                else if(ex instanceof java.io.IOException)android.util.Log.i("ConduitSync","Transfer stopped");
                else android.util.Log.i("ConduitSync","Preparation or import error");
                final String reason=failure;
                m.runOnUiThread(()->{if(active==link)error(reason);});
            }finally{link.close();}
        });
    }
    void preview(StationCopy plan,int revision,int skipped){preview(plan,revision,skipped,new PortableLogins());}
    void preview(StationCopy plan,int revision,int skipped,PortableLogins accounts){
        boolean blank=m.station().isEmpty();
        if(plan.favorites.isEmpty()){error("Setup missing. Check the sending device and try again.");return;}
        if(!blank&&!plan.call.equals(m.station())){error("Station changed. Start again.");return;}
        SharedPreferences cache=m.getSharedPreferences("globe."+plan.call,0);
        plan.grids.keySet().removeIf(k->j.prefs.contains("grid."+k));
        plan.estimates.entrySet().removeIf(e->j.prefs.contains("grid."+e.getKey())||
            !GlobeModel.Station.improves(cache.getString("at."+e.getKey(),""),e.getValue()));
        plan.names.keySet().removeIf(j.preferred.store::contains);
        android.util.Log.i("ConduitSync","Review ready");
        page("Review  ·  "+plan.call,plan.contacts.size()+" new contacts  ·  "+plan.known+" already here\n"+
            (plan.grids.size()+plan.estimates.size())+" grids  ·  "+plan.names.size()+" preferred names");
        if(plan.gains.isEmpty())text("This setup includes default sound and display settings. Finishing replaces those preferences and your favorites on this phone.",false);
        if(plan.conflicts>0)text(plan.conflicts+" differing entries kept on this device.",false);
        if(skipped>0)text(skipped+" local entries could not be shared.",false);
        TransferPreferences p=plan.extra;
        if(p!=null){
            String mode=p.enabled("companion")?"Radio companion":p.enabled("listenOnly")?"Listen only":"PTT enabled";
            String qrz=!p.auto?"Off":accounts.offersQrz()?"On for new manual saves":"Off · QRZ keys differ";
            text("QRZ · Send on Log caller",true);
            text(qrz+"  ·  "+Bands.label(p.band),false);
            if(p.auto&&accounts.offersQrz())text("New saves send call signs, time, mode, band and destination to QRZ. Confirm the band matches your radio use.",false);
            if(QrzJob.enabled(m,plan.call)&&(!p.auto||!accounts.offersQrz()||!p.band.equals(j.defaultBand())))
                text("Changing QRZ settings cancels waiting uploads on this phone.",false);
            text(mode+"  ·  "+(p.headset?"Bluetooth headset":p.phone?"Device audio":"Motorola only"),false);
            if(p.headset)text("Pair your headset on this phone. Assign its PTT button under Push to talk.",false);
            if(p.enabled("record"))text("Recording enabled. Record only with permission."+(p.enabled("transcribe")?" Transcription requires Whisper on this phone.":""),false);
            if(p.enabled("hamdb")||p.globe)text("HamDB lookups share call signs for enabled features.",false);
            if(p.enabled("liveDirectory"))text("RadioID lookups enabled for station details.",false);
            if(p.enabled("localGps")||p.enabled("txWeather")||p.enabled("deviceGrid"))
                text("Location features require permission on this phone.",false);
        }else text("Older setup · QRZ automatic uploads and other newer preferences are excluded.",false);
        text("Existing contacts stay unchanged. Imported history is never queued for upload.",false);
        if(accounts.kept>0)text(accounts.kept+" existing logins kept.",false);
        if(!accounts.labels.isEmpty()){
            if(accounts.labels.stream().anyMatch(name->name.startsWith("World Radio League")))
                text("Adding WRL enables automatic sync for new internet contacts. WRL entries use 70 cm and 440 MHz as placeholders. This phone checks the selected logbook first.",false);
            text("Missing logins",true);text(String.join("\n",accounts.labels),false);
        }
        text("Setup to copy",true);
        text(plan.favorites.size()+" favorites"+(plan.dmr>0?"\nDMR / P25  ·  "+plan.dmr:"")+(plan.nxdn>0?"\nNXDN  ·  "+plan.nxdn:"")+
            "\nReplace favorites and the IDs listed above. Copy display size, meter, compass, timer, clock, units, receive audio preferences, drafts and logbook filter.",false);
        acceptGain=p!=null;
        if(plan.speaker>=0){
            StringBuilder summary=new StringBuilder("Speaker boost ").append(TxGain.label(plan.speaker));
            for(TxGain mode:TxGain.values())summary.append("\n").append(mode.title).append("  ·  ").append(TxGain.label(plan.gains.get(mode)));
            text("Audio gain",true);text(summary.toString(),false);
            CheckBox gain=new CheckBox(m);
            gain.setText("Use these audio levels");gain.setTextColor(m.white);gain.setTextSize(16);
            gain.setMinHeight(d(48));gain.setChecked(acceptGain);gain.setOnCheckedChangeListener((button,on)->acceptGain=on);add(gain);
            text("Leave unchecked to keep this phone’s levels. Test the microphone offline before going live.",false);
        }
        finish.setVisibility(View.VISIBLE);finish.setOnClickListener(v->apply(plan,revision,accounts));
        action("Close without changes",this::dismiss);
    }
    void apply(StationCopy plan,int revision,PortableLogins accounts){
        if(!ready())return;
        if(m.master!=null||m.held||m.switching||m.dial.active||m.diagnostic){j.toast("Disconnect and finish any audio test first.");return;}
        if(j.revision!=revision||!(plan.call.equals(m.station())||m.station().isEmpty())){
            error("Logbook or station changed. Please sync again.");return;
        }
        try{
            plan.applySetup(m);
            if(acceptGain&&plan.speaker>=0)plan.applyGain(m);
            accounts.install();
            if(plan.extra!=null)plan.extra.apply(m,plan.call,accounts.matchingQrz(m,plan.call));
            SharedPreferences cache=m.getSharedPreferences("globe."+plan.call,0);
            fill(j.prefs,plan.grids,"grid.");fill(cache,plan.estimates,"at.");fill(j.preferred.store,plan.names,"");
            j.contacts.unregisterOnSharedPreferenceChangeListener(j.reindex);
            try{fill(j.contacts,plan.contacts,"");}finally{j.contacts.registerOnSharedPreferenceChangeListener(j.reindex);j.rebuild();}
            android.util.Log.i("ConduitSync","Setup and logbook applied");
            if(m.guide!=null)m.getSharedPreferences("setup",0).edit().remove(StartupGuide.STEP).apply();
            dismiss();j.toast("Transfer complete · "+plan.contacts.size()+" new contacts");
            m.recreate();
        }catch(Exception e){error("Could not finish. Review settings and logbook before retrying.");}
    }
    static void fill(SharedPreferences store,Map<String,String> values,String prefix){
        if(values.isEmpty())return;
        SharedPreferences.Editor edit=store.edit();
        for(Map.Entry<String,String> e:values.entrySet())
            if(!store.contains(prefix+e.getKey())||prefix.equals("at.")&&
                GlobeModel.Station.improves(store.getString(prefix+e.getKey(),""),e.getValue()))
                edit.putString(prefix+e.getKey(),e.getValue());
        edit.apply();
    }
}
