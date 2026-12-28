package local.relay.voice;

import java.io.IOException;

/** Checked at existing media wakeups. Never queue two registration changes.
 * Refresh runs on the audio session's public route, never a spare login. */
final class EchoRefresh {
    private static final long INTERVAL=300000;
    private long next;
    private boolean busy;
    private int failed;
    EchoRefresh(long now){next=now+INTERVAL;}
    long deadline(){return next;}
    boolean due(long now){
        if(busy||now<next)return false;
        busy=true;return true;
    }
    void done(long now,IOException error)throws IOException{
        if(!busy)throw new IllegalStateException();
        busy=false;
        if(error==null){failed=0;next=now+INTERVAL;return;}
        if(error instanceof EchoDirectory.Rejected||++failed>=3)throw error;
        next=now+(failed==1?15000:45000);
    }
}
