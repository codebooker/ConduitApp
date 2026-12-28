package local.relay.voice;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Official SRV owner and target only. Resolve the node before requesting a one-use credential. */
final class AslRoute {
    interface Access {
        AslRoute open(String station,String node,BooleanSupplier running)throws IOException;
        default AslRoute open(String station,String node,BooleanSupplier running,History history)throws IOException{
            return open(station,node,running);
        }
    }
    // Store only endpoints, never a previous DNS answer or login. The current
    // lookup supplies every candidate. Older attempts only affect ordering.
    static final class History {
        private volatile List<InetSocketAddress> recent=Collections.emptyList();
        private volatile InetSocketAddress confirmed;
        private volatile boolean more,attempted,cached;
        private boolean onlyNew,recovery;
        void inherit(History previous){
            recent=previous.recent;
            confirmed=previous.confirmed;
            recovery=true;
        }
        void requireNew(){onlyNew=true;}
        // A connected peer clears recent endpoints. A later network
        // handoff still needs an uncached lookup, even with no history.
        boolean freshLookup(){return recovery||onlyNew||attempted;}
        // Background recovery and the last manual attempt need the full timeout.
        boolean hasAlternative(){return more&&attempted&&(!recovery||onlyNew)&&recent.size()<3;}
        // A cached singleton still gets the full answer timeout. On silence
        // allow one fresh lookup, never another login to that same endpoint.
        InetSocketAddress resolved(InetSocketAddress address,boolean fresh)throws IOException{
            cached=!fresh;
            return verify(address);
        }
        boolean mayRecheck(){return cached&&attempted&&!recovery&&!onlyNew&&recent.size()==1;}
        InetSocketAddress verify(InetSocketAddress address)throws IOException{
            if(onlyNew&&recent.contains(address))throw new IOException("IAX node unavailable");
            return address;
        }
        void answered(){
            List<InetSocketAddress> attempts=recent;
            confirmed=attempts.isEmpty()?null:attempts.get(attempts.size()-1);
            recent=Collections.emptyList();more=false;
        }
        // Use the checked overload so route failures surface before the first
        // packet. Only classify errors here, never login or media failures.
        void connect(DatagramSocket socket,InetSocketAddress address)throws IOException{
            tried(address);
            try{
                socket.connect(address);
            }catch(SocketException|java.nio.channels.UnsupportedAddressTypeException cause){
                if(socket.isClosed())throw cause;
                NoRouteToHostException failure=new NoRouteToHostException("IAX route unavailable");
                failure.initCause(cause);
                throw failure;
            }
        }
        void tried(InetSocketAddress address){
            confirmed=null;
            List<InetSocketAddress> next=new ArrayList<>(recent);
            next.remove(address);
            next.add(address);
            if(next.size()>3)next.remove(0);
            recent=Collections.unmodifiableList(next);
            attempted=true;
        }
        // Only a manual cascade with multiple untried choices needs help.
        // Never delay the first dial, background recovery or the last leg.
        boolean needsTieBreak(){return onlyNew&&more&&recent.size()==1;}
        InetSocketAddress preferActive(InetSocketAddress chosen,InetSocketAddress active,
                List<InetAddress> addresses,Map<Integer,Integer> priorities){
            if(active==null||!usable(active.getAddress())||recent.contains(active)||
                !priorities.get(chosen.getPort()).equals(priorities.get(active.getPort())))return chosen;
            int index=addresses.indexOf(active.getAddress());
            return index<0?chosen:new InetSocketAddress(addresses.get(index),active.getPort());
        }
        InetSocketAddress chooseService(List<InetAddress> addresses,Map<Integer,Integer> priorities)throws IOException{
            // Prefer a different port after silence without crossing an SRV priority
            // boundary. Never carry a preference over to a retired IP or port.
            List<Integer> ports=new ArrayList<>(priorities.keySet());
            Map<Integer,Integer> attempts=new HashMap<>();
            for(InetSocketAddress address:recent)
                attempts.merge(address.getPort(),1,Integer::sum);
            InetSocketAddress last=confirmed;
            if(recovery&&!onlyNew&&recent.isEmpty()&&last!=null&&addresses.contains(last.getAddress()))
                attempts.put(last.getPort(),-1);
            ports.sort(Comparator.<Integer>comparingInt(priorities::get)
                .thenComparingInt(port->attempts.getOrDefault(port,0)));
            // With three equally ranked ports, rotating only the port can
            // spend the entire login budget on one unreachable IP. Keep
            // the chosen port and prefer another current IP on the last try.
            List<InetSocketAddress> tried=recent;
            if(tried.size()==2&&tried.get(0).getAddress().equals(tried.get(1).getAddress())){
                InetAddress silent=tried.get(0).getAddress();
                addresses=new ArrayList<>(addresses);
                addresses.sort(Comparator.comparingInt(ip->ip.equals(silent)?1:0));
            }
            return choose(addresses,ports,true);
        }
        InetSocketAddress choose(List<InetAddress> addresses,List<Integer> ports,boolean publicOnly)throws IOException{
            List<InetSocketAddress> previous=recent;
            more=attempted=false;
            // Recover on the endpoint that answered, if it still appears
            // in the fresh lookup at the first advertised port. Use the
            // fresh address object and consume the preference on attempt.
            InetSocketAddress last=confirmed;
            if(recovery&&!onlyNew&&previous.isEmpty()&&last!=null&&!ports.isEmpty()
                    &&ports.get(0)==last.getPort()){
                int index=addresses.indexOf(last.getAddress());
                if(index>0){
                    addresses=new ArrayList<>(addresses);
                    addresses.add(0,addresses.remove(index));
                }
            }
            // A resolver may group every AAAA record ahead of every A
            // record. Keep its first choice, then try the other family
            // before spending all three attempts on a broken path.
            if(!publicOnly&&!previous.isEmpty()){
                boolean lastV6=previous.get(previous.size()-1).getAddress() instanceof Inet6Address;
                addresses=new ArrayList<>(addresses);
                addresses.sort(Comparator.comparingInt(ip->(ip instanceof Inet6Address)==lastV6?1:0));
            }
            InetSocketAddress oldest=null,first=null;
            int rank=Integer.MAX_VALUE;
            for(int port:ports)for(InetAddress ip:addresses){
                if(publicOnly&&!usable(ip))continue;
                InetSocketAddress candidate=new InetSocketAddress(ip,port);
                int index=previous.indexOf(candidate);
                if(index<0){
                    if(first==null)first=candidate;
                    else if(!first.equals(candidate)){more=true;return first;}
                    continue;
                }
                if(index<rank){rank=index;oldest=candidate;}
            }
            if(first!=null)return first;
            if(oldest==null)throw new IOException(publicOnly?"AllStarLink address unavailable":"IAX node unavailable");
            return verify(oldest);
        }
    }
    final InetAddress address;
    final int port;
    private byte[] token;
    AslRoute(InetAddress address,int port,byte[] token)throws IOException{
        if(!usable(address)||port<=0||port>65535||!validToken(token))throw new IOException("Invalid AllStarLink route");
        this.address=address;this.port=port;this.token=token;
    }
    static boolean validToken(byte[] token){
        if(token==null||token.length!=64)return false;
        for(byte b:token)if(!(b>='0'&&b<='9'||b>='a'&&b<='f'||b>='A'&&b<='F'))return false;
        return true;
    }
    synchronized byte[] take()throws IOException{
        if(token==null)throw new IOException("AllStarLink token already consumed");
        byte[] result=token;token=null;return result;
    }
    static boolean usable(InetAddress ip){
        if(!(ip instanceof Inet4Address)||ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()
            ||ip.isSiteLocalAddress()||ip.isMulticastAddress())return false;
        int a=ip.getAddress()[0]&255,b=ip.getAddress()[1]&255;
        return a!=0&&a<224&&!(a==100&&b>=64&&b<=127);
    }
    static String name(String number){return number+".nodes.allstarlink.org";}
    static String query(String number){return "_iax._udp."+name(number);}
    static byte[] request(String node)throws IOException{
        if(!node.matches("[1-9][0-9]{3,6}"))throw new IOException("Invalid node");
        java.io.ByteArrayOutputStream raw=new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out=new java.io.DataOutputStream(raw);
        out.writeShort(java.util.concurrent.ThreadLocalRandom.current().nextInt(65536));
        out.writeShort(256);out.writeShort(1);out.writeShort(0);out.writeInt(0);
        for(String label:query(node).split("[.]")){out.writeByte(label.length());out.writeBytes(label);}
        out.writeByte(0);out.writeShort(33);out.writeShort(1);
        return raw.toByteArray();
    }
    static final class Target {
        final String host;final int port;
        Target(String host,int port){this.host=host;this.port=port;}
    }
    private static final class Reader {
        final byte[] message;
        int pos;
        Reader(byte[] wire){message=wire;}
        IOException invalid(){return new IOException("Invalid AllStarLink DNS response");}
        int u8()throws IOException{
            if(pos>=message.length)throw invalid();
            return message[pos++]&255;
        }
        int u16()throws IOException{return u8()*256+u8();}
        String domain()throws IOException{
            int back=-1;
            StringBuilder s=new StringBuilder();
            for(int count=0;count<128;count++){
                int length=u8();
                if(length==0){
                    if(back!=-1)pos=back;
                    return s.toString().toLowerCase(Locale.ROOT);
                }
                if((length&192)==192){
                    int pointer=(length&63)*256+u8();
                    if(pointer>=pos-2||pointer<12)throw invalid();
                    if(back<0)back=pos;
                    pos=pointer;continue;
                }
                if(length>63||s.length()+length>253)throw invalid();
                if(s.length()>0)s.append('.');
                for(int i=0;i<length;i++){
                    int c=u8();
                    if(!(c>='A'&&c<='Z'||c>='a'&&c<='z'||c>='0'&&c<='9'||c=='_'||c=='-'))throw invalid();
                    s.append((char)c);
                }
            }
            throw invalid();
        }
    }
    static Target parse(String node,byte[] wire)throws IOException{
        Target result=service(node,wire);
        if(result==null)throw new IOException("AllStarLink node offline");
        return result;
    }
    static Target service(String node,byte[] wire)throws IOException{
        List<Integer> ports=services(node,wire);
        return ports.isEmpty()?null:new Target(name(node),ports.get(0));
    }
    static List<Integer> services(String node,byte[] wire)throws IOException{
        return new ArrayList<>(servicePriorities(node,wire).keySet());
    }
    static Map<Integer,Integer> servicePriorities(String node,byte[] wire)throws IOException{
        Reader r=new Reader(wire);
        r.u16();
        if((r.u16()&0xfa0f)!=0x8000||r.u16()!=1)throw r.invalid();
        int records=r.u16(),total=records+r.u16()+r.u16();
        if(!r.domain().equals(query(node))||r.u16()!=33||r.u16()!=1||total>128)throw r.invalid();
        Map<Integer,List<Integer>> ranked=new TreeMap<>();
        for(int i=0;i<total;i++){
            String owner=r.domain();int type=r.u16(),cls=r.u16();r.u16();r.u16();
            int size=r.u16(),end=r.pos+size;
            if(end>wire.length)throw r.invalid();
            if(i<records){
                if(type!=33||cls!=1||!owner.equals(query(node)))throw r.invalid();
                int priority=r.u16();r.u16();int port=r.u16();
                String host=r.domain();
                if(r.pos!=end||port==0)throw r.invalid();
                if(host.equals(node+".remotebase.nodes.allstarlink.org"))throw new IOException("Remote base not supported");
                if(!host.equals(name(node)))throw r.invalid();
                ranked.computeIfAbsent(priority,key->new ArrayList<>()).add(port);
            }
            r.pos=end;
        }
        if(r.pos!=wire.length)throw r.invalid();
        Map<Integer,Integer> ports=new LinkedHashMap<>();
        for(Map.Entry<Integer,List<Integer>> group:ranked.entrySet())
            for(int port:group.getValue())ports.putIfAbsent(port,group.getKey());
        return ports;
    }
}
