package local.relay.voice;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.function.Function;
import java.util.function.Supplier;

/** One lookup and login. The radio worker takes the first snapshot, never Swing. */
final class AslPath implements Supplier<Object> {
    // Registration refresh must not occupy the active radio's PTT probes.
    private static final RouteProbe<long[][]> routes=new RouteProbe<>("Conduit AllStarLink route ",250);
    static long[] route(byte[] address){
        return address==null||address.length==4?Session.routePath(address,0):null;
    }
    final Function<byte[],long[]> lookup;
    private final Supplier<long[]> ipv6;
    private long[][] initial,selected;
    private byte[] node;
    private volatile boolean changed;

    AslPath(){this(AslPath::route,()->Session.routePath(null,6));}
    AslPath(Function<byte[],long[]> lookup){this(lookup,()->new long[0]);}
    AslPath(Function<byte[],long[]> lookup,Supplier<long[]> ipv6){
        this.lookup=lookup;this.ipv6=ipv6;
    }

    private long[][] snapshot(byte[] address){
        var query=lookup;
        // The node is IPv4, but DNS and the portal may use IPv6. Sample
        // both defaults within one deadline, including on lease refresh.
        var v6=ipv6;
        try{return routes.read(()->{
            var path=query.apply(address);
            if(path==null)return null;
            if(address!=null)return new long[][]{path};
            var other=v6.get();
            return other==null?null:new long[][]{path,other};
        });}
        catch(IOException unavailable){changed=true;return null;}
    }
    public Object get(){
        if(changed)return null;
        long[][] current=snapshot(null);
        if(initial==null)initial=current;
        if(current==null||!Arrays.deepEquals(initial,current)||
                node!=null&&!Arrays.deepEquals(selected,snapshot(node))){
            changed=true;
            return null;
        }
        return this;
    }
    void check()throws IOException{
        if(get()==null)throw new IOException(Thread.currentThread().isInterrupted()?
            "AllStarLink cancelled":"AllStarLink network unavailable");
    }
    InetSocketAddress select(InetSocketAddress target,AslRoute.History history)throws IOException{
        check();
        node=target.getAddress().getAddress();
        selected=snapshot(node);
        if(selected==null){
            // An unreachable candidate on a stable network may still have
            // an alternate. A changed network invalidates the whole lookup.
            node=null;
            check();
            history.tried(target);
            throw new java.net.NoRouteToHostException();
        }
        check();
        return target;
    }
}
