package local.relay.voice;

import java.io.IOException;
import java.util.Locale;

/** A short lease on one Android communication route. No media-only or built-in fallback. */
final class VoiceHeadset implements AutoCloseable {
    static final class RouteIssue extends IOException {
        RouteIssue(String message){super(message);}
    }
    static final class Endpoint {
        final int id,type;
        final String address;
        Endpoint(int id,int type,String value){
            this.id=id;this.type=type;
            address=hidden(value)?"":value.toUpperCase(Locale.ROOT);
        }
        static boolean hidden(String value){
            return value==null||value.isEmpty()||value.equals("00:00:00:00:00:00")||value.equals("02:00:00:00:00:00");
        }
        static boolean compatible(String a,String b){
            return hidden(a)||hidden(b)||a.equalsIgnoreCase(b);
        }
        boolean pairsWith(Endpoint input){
            return input!=null&&type==input.type&&
                compatible(address,input.address);
        }
        // Android may recycle a port number or allocate a new one after
        // a dead track. Keep live leases strict, compare identity on reopen.
        void checkReopen(Endpoint previous)throws RouteIssue{
            if(previous==null||same(previous))return;
            if(type==previous.type&&!address.isEmpty()&&address.equals(previous.address))return;
            throw new RouteIssue("Bluetooth headset changed");
        }
        // The Motorola button link identifies the handset independently
        // of Android audio. A newly visible address can confirm a previously
        // hidden port. Never use a new hidden port to resume a partial frame.
        void checkHandsetReopen(Endpoint previous,String paired)throws RouteIssue{
            if(previous==null)return;
            if(type==previous.type&&previous.address.isEmpty()&&!address.isEmpty()
                &&address.equalsIgnoreCase(paired))return;
            checkReopen(previous);
        }
        boolean same(Endpoint other){
            return other!=null&&id==other.id&&type==other.type&&address.equals(other.address);
        }
    }
    interface Port {
        Endpoint[] outputs();
        Endpoint[] inputs();
        boolean request(int id);
        Endpoint current();
        Runnable observe(java.util.function.Consumer<Endpoint> listener);
        void clear();
        void check()throws IOException;
        long now();
        void pause()throws InterruptedException;
    }
    final Port port;
    Endpoint speaker,mic;
    private String savedAddress="";
    String savedAddress(){return savedAddress;}
    // A short switch can begin and end between two route snapshots.
    // Keep the callback independent of the Activity and audio worker.
    private static final class RouteGuard {
        final Endpoint expected;
        volatile boolean lost;
        RouteGuard(Endpoint expected){this.expected=expected;}
        void changed(Endpoint device){if(!expected.same(device))lost=true;}
    }
    private RouteGuard guard;
    private Runnable removeObserver;
    private boolean requested;
    VoiceHeadset(Port port){this.port=port;}
    static Endpoint select(Endpoint[] outputs,String saved)throws IOException{
        if(saved.isEmpty()){
            if(outputs.length!=1)throw new RouteIssue(outputs.length==0?
                "Connect a Bluetooth headset with call audio":"Connect only one Bluetooth headset");
            return outputs[0];
        }
        Endpoint match=null;
        for(Endpoint output:outputs)if(saved.equals(output.address)){
            if(match!=null)throw new RouteIssue("Multiple routes for saved headset");
            match=output;
        }
        if(match==null)throw new RouteIssue("Reconnect your saved headset or change it in Sound");
        return match;
    }
    void open()throws IOException,InterruptedException{open("");}
    void open(String saved)throws IOException,InterruptedException{open(saved,null);}
    void open(String saved,Endpoint previous)throws IOException,InterruptedException{
        open(saved,previous,true);
    }
    private Endpoint microphone(String saved)throws IOException{
        Endpoint match=null;
        for(Endpoint input:port.inputs()){
            if(!speaker.pairsWith(input))continue;
            if(!saved.isEmpty()&&!saved.equals(input.address))continue;
            if(match!=null)throw new RouteIssue("Multiple Bluetooth microphones");
            match=input;
        }
        return match;
    }
    void open(String saved,Endpoint previous,boolean requireMic)throws IOException,InterruptedException{
        open(saved,previous,requireMic,false);
    }
    private static boolean listed(Endpoint[] devices,String saved){
        for(Endpoint device:devices)if(saved.equals(device.address))return true;
        return false;
    }
    private void checkDeadline(long until)throws RouteIssue{
        if(port.now()>=until)throw new RouteIssue("Bluetooth call audio did not connect");
    }
    void open(String saved,Endpoint previous,boolean requireMic,boolean streaming)throws IOException,InterruptedException{
        // Audio service calls can block across sleep or a phone call. Use
        // one elapsed deadline from discovery through the final route check.
        long until=port.now()+3500;
        port.check();
        checkDeadline(until);
        Endpoint[] devices=port.outputs();
        checkDeadline(until);
        // Android can briefly withdraw the saved call output during hangup.
        // Allow six 40 ms waits only at stream startup, never on PTT or
        // after a live route change. Recheck cancellation and call ownership.
        if(streaming&&!requireMic&&previous==null&&!saved.isEmpty()&&!listed(devices,saved)){
            // Leave one scheduler tick of slack for binder and sleep overhead.
            long limit=Math.min(until,port.now()+280);
            for(int i=0;i<6&&port.now()<limit;i++){
                port.pause();
                port.check();
                if(port.now()>limit)break;
                Endpoint[] retry=port.outputs();
                if(port.now()>limit)break;
                devices=retry;
                if(listed(devices,saved))break;
            }
        }
        speaker=select(devices,saved);
        savedAddress=saved;
        speaker.checkReopen(previous);
        port.check();
        checkDeadline(until);
        if(!port.request(speaker.id))throw new RouteIssue("Bluetooth headset unavailable");
        requested=true;
        boolean waitingForMic=false;
        while(port.now()<until){
            port.check();
            checkDeadline(until);
            waitingForMic=false;
            if(speaker.same(port.current())){
                checkDeadline(until);
                // A call output can be ready before Android publishes its input.
                mic=requireMic?microphone(saved):null;
                waitingForMic=requireMic&&mic==null;
                if(!waitingForMic){
                    if(requireMic)checkDeadline(until);
                    port.check();
                    checkDeadline(until);
                    guard=new RouteGuard(speaker);
                    try{removeObserver=port.observe(guard::changed);}
                    catch(RuntimeException unavailable){/* Retain per-buffer route checks. */}
                    checkDeadline(until);
                    verify();
                    port.check();
                    checkDeadline(until);
                    if(interrupted())throw new RouteIssue("Bluetooth headset disconnected");
                    return;
                }
            }
            if(port.now()<until)port.pause();
        }
        throw new RouteIssue(!waitingForMic||saved.isEmpty()?"Bluetooth call audio did not connect":
            "Check saved headset mic in Sound");
    }
    boolean interrupted(){return !requested||guard==null||guard.lost;}
    private long checkedAt;
    // Only the pre-decode guard may reuse a recent snapshot. Every output
    // write, retry, drain and mic check still asks Android for a fresh route.
    void beforeDecode()throws IOException{
        if(removeObserver!=null&&!interrupted()){
            long age=port.now()-checkedAt;
            if(age>=0&&age<=20&&!interrupted())return;
        }
        verify();
    }
    void verify()throws IOException{
        if(!interrupted()){
            checkedAt=port.now();
            guard.changed(port.current());
        }
        if(interrupted())throw new RouteIssue("Bluetooth headset disconnected");
    }
    public void close(){
        if(!requested)return;
        requested=false;
        Runnable remove=removeObserver;
        removeObserver=null;
        if(remove!=null)try{remove.run();}catch(RuntimeException ignored){}
        try{port.clear();}catch(RuntimeException ignored){}
    }
}
