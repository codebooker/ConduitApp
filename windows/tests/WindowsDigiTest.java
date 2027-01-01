package local.relay.voice;

import javax.swing.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class WindowsDigiTest {
    static Conduit app;
    static void run(Runnable job)throws Exception{
        SwingUtilities.invokeAndWait(job);
        DigiQsl.worker.submit(()->{}).get(5,TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(()->{});
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsDigiTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            run(()->{
                com.formdev.flatlaf.FlatDarkLaf.setup();Skin.theme();
                try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                app.station.call.setText("N0ABC");
            });
            var b=app.books;var d=b.digi;
            assert Vault.keys.absolutePath().startsWith("/Conduit-layout-");
            String token=UUID.randomUUID().toString();
            var posts=new AtomicInteger();var gets=new AtomicInteger();
            var row=LogbookTest.row("K2ABC",1700000000000L).put("target","M17-M17 C").put("wrlSent","verified").put("sent",true);
            row.remove("band");String initial=row.toString(),band=b.defaultBand();
            run(()->{
                d.transport=k->(path,body)->new JSONObject().put("callsign","K2ABC");
                d.checkToken(b.call,token,d.slot());
            });
            run(()->{
                assert !d.linked();
                d.transport=k->(path,body)->{
                    assert k.equals(token);
                    if(path.equals("me")){assert body==null;return new JSONObject().put("callsign","N0ABC");}
                    if(path.equals("sends")){
                        assert body==null;gets.incrementAndGet();
                        return new JSONObject().put("sends",new JSONArray().put(new JSONObject().put("sendId","fixture").put("state","sent")));
                    }
                    assert path.equals("qsos");
                    int n=posts.incrementAndGet();
                    String adif=body.getString("adif");
                    var result=new JSONObject().put("qsoId","fixture").put("status","created");
                    if(n==1){
                        assert !body.getBoolean("send")&&adif.contains("<RST_SENT:2>59");
                    }else{
                        assert n==2&&body.getBoolean("send")&&adif.contains("<RST_SENT:2>57");
                        result.put("send",new JSONObject().put("status","queued").put("sendId","fixture"));
                    }
                    return new JSONObject().put("results",new JSONArray().put(result));
                };
                d.checkToken(b.call,token,d.slot());
            });
            run(()->{
                assert d.linked()&&!d.log.isSelected()&&!d.cards.isSelected()&&!d.cards.isEnabled();
                app.station.call.setText("K1XYZ");assert !d.linked();
                app.station.call.setText("N0ABC");assert d.linked();
                d.log.doClick(0);assert d.active()&&!d.cards.isSelected();
                d.logged(new JSONObject(initial).put("saved",false));
                d.logged(new JSONObject(initial).put("imported",true));
                d.logged(new JSONObject(initial).put("fromWRL",true));
                b.book.list.add(row);
                d.submitChoice(row,b.call,d.key(row),2,0);
                assert row.toString().equals(initial)&&posts.get()==0;
                d.submitChoice(row,b.call,d.key(row),0,Arrays.asList(DigiQsl.bands()).indexOf("2M"));
            });
            run(()->{
                var saved=b.book.list.stream().filter(o->o.optString("id").equals(row.optString("id"))).findFirst().orElseThrow();
                assert saved.getLong("time")==row.getLong("time")&&saved.getBoolean("sent");
                assert saved.getString("wrlSent").equals("verified")&&saved.getString("band").equals("2M");
                assert b.defaultBand().equals(band)&&d.state(saved).equals("Logged")&&posts.get()==1;
                d.report.setSelectedItem("57");d.submitChoice(saved,b.call,d.key(saved),1,-1);
            });
            run(()->{
                var saved=b.book.list.stream().filter(o->o.optString("id").equals(row.optString("id"))).findFirst().orElseThrow();
                assert d.state(saved).equals("Card queued");d.manual(saved);
            });
            run(()->{
                assert posts.get()==2&&gets.get()==1;
                assert b.book.list.stream().anyMatch(o->d.state(o).equals("Card sent"));
                try{
                    byte[] sync=DeviceCopy.capture(app,b.call).encode();
                    assert !new String(sync,java.nio.charset.StandardCharsets.ISO_8859_1).contains(token);
                    assert b.book.list.stream().noneMatch(x->x.toString().contains(token));
                }catch(Exception e){throw new AssertionError(e);}
            });
            var second=LogbookTest.row("K3ABC",1700000200000L);
            var attempts=new AtomicInteger();
            run(()->{
                b.prefs.putBoolean("cards",true);d.reload();
                d.report.setSelectedIndex(0);
                d.transport=k->(path,body)->{
                    assert body.getBoolean("send")&&!body.getString("adif").contains("RST_SENT");
                    attempts.incrementAndGet();
                    throw new java.io.IOException("synthetic response lost");
                };
                d.logged(second);
            });
            run(()->{
                assert attempts.get()==1&&d.state(second).contains("before retrying");
                d.logged(second);
            });
            run(()->{
                assert attempts.get()==1;
                System.out.println("PASS device sync exclusion, Home automatic card, explicit blank RS and no retry after uncertain POST");
                d.disconnect();assert !d.linked()&&!d.active()&&!d.cards.isSelected();
                app.dispose();
            });
            Conduit.profile.removeNode();
            System.out.println("PASS DigiQSL simulated verification, station binding, opt-ins, old M17 cancel/save, receipts, card refresh and disconnect");
            System.exit(0);
        }catch(Throwable e){e.printStackTrace();System.exit(1);}
    }
}
