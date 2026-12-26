package local.relay.voice;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.Arrays;

/** Reconstruct a saved destination after verifying its station and profile. Never retain decrypted login bytes. */
final class ServiceRoute {
    // A retry must not silently change the station or turn a receive-only
    // NXDN connection into a transmit-capable one after an identity edit.
    static boolean sameRadio(Context app,Master previous,int n){
        if(Destination.m17(n))return previous.m17!=null&&previous.tg==n;
        if(Destination.ysf(n))return previous.ysf!=null&&previous.tg==n;
        if(previous.m17!=null||previous.ysf!=null)return false;
        if(Destination.nxdn(n)){
            int id=Nxdn.radioId(app.getSharedPreferences("identity",0).getString("nxdn."+previous.call,""));
            return previous.nxdn!=null&&previous.tg==n&&previous.id==id;
        }
        if(Destination.p25(n))
            return previous.p25!=null&&previous.tg==n&&previous.id!=0&&previous.id==Login.radioId(app,previous.call);
        return previous.nxdn==null&&previous.p25==null;
    }
    // ConnectivityManager can stall across a handoff. Bound setup reads
    // using the discovery pool. Workers only read the network and never
    // own the session or perform registration on a late result.
    static <T> java.util.function.Supplier<T> dialNetwork(
            java.util.function.Supplier<T> read,
            java.util.function.BooleanSupplier running){
        return ()->{
            try{return AslDns.snapshot(read,running);}
            catch(java.io.IOException unavailable){return null;}
        };
    }
    static java.util.function.Supplier<?> dialPath(
            java.util.function.Supplier<android.net.Network> read,
            java.util.function.Function<android.net.Network,NodeRegistry.RegistrationPath> links,
            java.util.function.BooleanSupplier running){
        // Only setup compares these keys. A link read can straddle a
        // default change, so verify the owner again within the same budget.
        return dialNetwork(()->{
            android.net.Network network=read.get();
            if(network==null)return null;
            var path=links.apply(network);
            if(path==null||!network.equals(read.get()))return null;
            return path.dialKey(network);
        },running);
    }
    static Master guardSetup(Context app,Master client){
        if(client.el!=null||client.iax!=null)return client;
        android.net.ConnectivityManager cm=app.getSystemService(android.net.ConnectivityManager.class);
        client.setupPath=dialPath(cm::getActiveNetwork,
            n->NodeRegistry.RegistrationPath.read(cm,n),()->!client.cancelled);
        return client;
    }
    static Master echo(Context app,String call,int destination,byte[] account,Master.Listener events){
        android.net.ConnectivityManager cm=app.getSystemService(android.net.ConnectivityManager.class);
        Master client=new Master(call,destination,account,events);
        client.el.currentNetwork=dialPath(cm::getActiveNetwork,
            n->NodeRegistry.RegistrationPath.read(cm,n),client.el::running);
        return client;
    }
    static Master iax(Context app,String call,IaxNode node,byte[] secret,Master.Listener events){
        Master client=new Master(call,node,secret,events);
        android.net.ConnectivityManager cm=app.getSystemService(android.net.ConnectivityManager.class);
        client.iax.currentNetwork=dialPath(cm::getActiveNetwork,
            n->NodeRegistry.RegistrationPath.read(cm,n),client.iax::running);
        return client;
    }
    static Master open(Context app,Master previous,int n,String sealed,Master.Listener events,
                       boolean phone,boolean headset,boolean companion)throws Exception{
        Master next=restore(app,previous,n,sealed,events,phone,headset,companion);
        guardSetup(app,next);
        next.recoverFrom(previous);
        return next;
    }
    private static Master restore(Context app,Master previous,int n,String sealed,Master.Listener events,
                                  boolean phone,boolean headset,boolean companion)throws Exception{
        String call=app.getSharedPreferences("identity",0).getString("call","");
        SharedPreferences settings=app.getSharedPreferences("journal",0);
        SharedPreferences buttons=app.getSharedPreferences("buttons",0);
        if(previous.parrot||!sameRadio(app,previous,n)||!RadioNoticePage.confirmed(app)||!LoginInput.sameStation(previous.call,call)||
           buttons.getBoolean("phone",phone)!=phone||(phone&&buttons.getBoolean("voiceHeadset",false))!=headset||
           settings.getBoolean("companion",false)!=companion||
           previous.listenOnly!=(settings.getBoolean("listenOnly",false)||companion||Destination.xrf(n)||Destination.nxdn(n)&&previous.id==0))
            throw new IllegalStateException();
        if(n>0)return new Login(app,Destination.network(n)).reopen(call,sealed,n,events);
        if(Destination.echoLink(n)||Destination.iax(n)||Destination.node(n)||Destination.asl(n)){
            String current=Destination.echoLink(n)?EchoSetup.prefs(app).getString(call,""):
                Destination.node(n)?NodeRegistry.record(app,call):
                Destination.asl(n)?AslPortal.record(app,call):IaxSetup.prefs(app).getString(IaxSetup.key(call,n),"");
            if(current.isEmpty()||!current.equals(sealed))throw new IllegalStateException();
            if(Destination.echoLink(n)){
                byte[] data=EchoSetup.open(call,sealed);
                try{return echo(app,call,n,data,events);}
                finally{Arrays.fill(data,(byte)0);}
            }
            if(Destination.iax(n)){
                Master[] created=new Master[1];
                IaxSetup.open(call,n,sealed,(node,secret)->created[0]=iax(app,call,node,secret,events));
                return created[0];
            }
            if(Destination.node(n)&&NodeRegistry.number(sealed).equals(Destination.target(n).substring(5)))
                throw new IllegalStateException();
            IaxNode route=Destination.node(n)?new IaxNode(n,new NodeRegistry(app,sealed)):
                new IaxNode(n,new AslPortal(app,sealed));
            return iax(app,call,route,null,events);
        }
        if(Destination.nxdn(n)||Destination.p25(n))return new Master(call,previous.id,n,events);
        if(Destination.ysf(n))return new Master(call,n,events);
        char module=Destination.module(n);
        String ref=Destination.ref(n);
        if(Destination.m17(n)){
            M17Hosts.Entry entry=previous.m17.entry;
            if(!entry.ref.equals(ref)||!entry.offers(module))throw new IllegalStateException();
            return new Master(call,entry,module,events,n==Destination.M17_ECHO);
        }
        if(previous.star==null||!previous.target().equals(Destination.target(n)))throw new IllegalStateException();
        return new Master(call,ref,module,Destination.host(n),Destination.xrf(n)?DExtra.PORT:20001,events);
    }
}
