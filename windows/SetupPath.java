package local.relay.voice;

import java.io.IOException;
import java.util.Arrays;
import java.util.function.Supplier;

/** Default routes for one radio setup. No network traffic. */
final class SetupPath implements Supplier<Object> {
    private static final RouteProbe<long[][]> probes=new RouteProbe<>("Conduit setup route ",250);
    private final Supplier<long[][]> lookup;
    private long[][] initial;
    private boolean retired;
    private volatile boolean displaced;
    boolean displaced(){return displaced;}

    SetupPath(){this(()->new long[][]{Session.routePath(null,0),Session.routePath(null,6)});}
    SetupPath(Supplier<long[][]> lookup){this.lookup=lookup;}

    // DNS and the selected peer can use different IP families. A change
    // to either default retires this attempt, even if it later changes back.
    // Empty tables are valid for VPNs with destination-specific routes.
    public synchronized Object get(){
        if(retired)return null;
        try{
            var current=probes.read(lookup);
            if(current!=null&&current[0]!=null&&current[1]!=null){
                if(initial==null)initial=current;
                if(Arrays.deepEquals(initial,current))return this;
                displaced=true;
            }
        }catch(IOException unavailable){ /* abandon this attempt */ }
        retired=true;
        return null;
    }
}
