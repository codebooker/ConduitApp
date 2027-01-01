package local.relay.voice;

import java.util.concurrent.*;
import java.util.prefs.Preferences;
import javax.swing.SwingUtilities;
import static local.relay.voice.CallerDirectory.*;

public class CallerTest {
    public static void main(String[] args)throws Exception{
        var prefs=Preferences.userRoot().node("Conduit-test-"+java.util.UUID.randomUUID());
        try{
            var done=new Semaphore(0);
            var directory=new CallerDirectory(prefs,done::release);
            var a=new Key("liveDirectory","3100001");var b=new Key("liveDirectory","3100002");
            var n=new Key("nxdnNames","31001");
            var wait=new CountDownLatch(1);
            directory.source=(key,active)->{
                if(key.equals(a)){wait.await();return new Match("K1ABC","Alex");}
                if(key.equals(n))return new Match("N0ABC","Taylor");
                return null;
            };
            for(String key:new String[]{"liveDirectory","starNames","ysfNames","m17Names","nxdnNames"}){
                var caller=new Key(key,"N0ABC");
                assert directory.enabled(caller):key;
                prefs.putBoolean(key,false);
                assert !new CallerDirectory(prefs,()->{}).enabled(caller):key;
                if(!key.equals("nxdnNames"))assert !directory.enabled(a);
                prefs.remove("liveDirectory");
                prefs.remove(key);
            }
            assert directory.enabled(a)&&directory.enabled(n);
            prefs.putBoolean(a.type(),false);
            directory.request(a);assert directory.pending.isEmpty();
            prefs.putBoolean(a.type(),true);prefs.putBoolean(n.type(),true);
            SwingUtilities.invokeAndWait(()->{directory.request(a);directory.request(b);directory.request(n);});
            assert done.tryAcquire(2,4,TimeUnit.SECONDS);
            assert directory.get(a)==null&&directory.get(b)==null&&directory.get(n).call().equals("N0ABC");
            assert directory.reason(b).equals("No match");
            wait.countDown();assert done.tryAcquire(4,TimeUnit.SECONDS);
            assert new CallerDirectory(prefs,()->{}).get(a).call().equals("K1ABC")&&directory.get(b)==null;
            prefs.putBoolean(a.type(),false);directory.reset();assert directory.get(a)==null;
            prefs.putBoolean(a.type(),true);
            directory.source=(key,active)->{throw new java.net.SocketTimeoutException();};
            directory.request(b);assert done.tryAcquire(4,TimeUnit.SECONDS);assert directory.reason(b).equals("Directory unavailable");
            directory.reset();var completed=new CountDownLatch(1);var ready=new CountDownLatch(1);
            directory.source=(key,active)->{ready.countDown();completed.await();return new Match("N1XYZ","Pat");};
            directory.request(b);assert ready.await(4,TimeUnit.SECONDS);
            SwingUtilities.invokeAndWait(()->{prefs.putBoolean(a.type(),false);directory.reset();prefs.putBoolean(a.type(),true);completed.countDown();});
            assert !done.tryAcquire(250,TimeUnit.MILLISECONDS)&&directory.get(b)==null;
            var conflict=new CallerName(a.raw());conflict.add(a.raw(),"K1ABC","Alex");conflict.add(a.raw(),"N1XYZ","Pat");assert conflict.call().isEmpty();
            System.out.println("PASS privacy, late ID, NXDN, cache reload, miss, timeout, conflicts and stale response");
        }finally{prefs.removeNode();}
    }
}
