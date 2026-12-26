package local.relay.voice;

final class LoginInput {
    // A direct contact is a valid explicit choice, never a setup default.
    static int brandMeisterTarget(int selected,Iterable<Integer> favorites){
        if(selected>0&&Destination.valid(selected)&&!Destination.homebrew(selected))return selected;
        for(int n:favorites)if(n>0&&n<Destination.PRIVATE)return n;
        return 91;
    }
    static boolean sameStation(String saved,String current){
        return saved!=null&&!saved.isEmpty()&&saved.equals(current);
    }
    static boolean id(String text){return text.matches("[1-9][0-9]{6}");}
    static boolean suffix(String text){return text.matches("[0-9]{2}");}
    // Parse locally. Never pass a malformed literal to DNS or carry a
    // scoped link-local address from Wi-Fi onto another interface.
    static java.net.InetAddress ipv6(String value){
        IllegalArgumentException invalid=new IllegalArgumentException("Check the IPv6 address in brackets");
        if(value.length()>39||!value.matches("[0-9a-fA-F:]+"))throw invalid;
        String[] halves=value.split("::",-1);
        if(halves.length>2)throw invalid;
        int used=0;
        byte[] bytes=new byte[16];
        for(int side=0;side<halves.length;side++){
            if(halves[side].isEmpty())continue;
            String[] words=halves[side].split(":",-1);
            used+=words.length;
            if(used>8||halves.length==2&&used==8)throw invalid;
            int offset=side==0?0:16-2*words.length;
            for(String word:words){
                if(word.isEmpty()||word.length()>4)throw invalid;
                int v=Integer.parseInt(word,16);
                bytes[offset++]=(byte)(v>>8);bytes[offset++]=(byte)v;
            }
        }
        if(halves.length==1&&used!=8)throw invalid;
        try{
            java.net.InetAddress ip=java.net.InetAddress.getByAddress(bytes);
            if(!(ip instanceof java.net.Inet6Address)||ip.isAnyLocalAddress()||ip.isMulticastAddress()||ip.isLinkLocalAddress())throw invalid;
            return ip;
        }catch(java.net.UnknownHostException impossible){throw invalid;}
    }
    private static int bracketEnd(String endpoint){
        int end=endpoint.indexOf(']');
        if(end<2||end+1<endpoint.length()&&endpoint.charAt(end+1)!=':')
            throw new IllegalArgumentException("Use [IPv6] or [IPv6]:port");
        ipv6(endpoint.substring(1,end));
        return end;
    }
    static String endpointHost(String endpoint){
        if(endpoint.startsWith("["))return endpoint.substring(1,bracketEnd(endpoint));
        int pos=endpoint.indexOf(':');
        String name=pos<0?endpoint:endpoint.substring(0,pos);
        if(!host(name))throw new IllegalArgumentException("Check master hostname");
        return name;
    }
    static int endpointPort(String endpoint){
        int pos=endpoint.indexOf(':',endpoint.startsWith("[")?bracketEnd(endpoint)+1:0);
        if(pos<0)return 62031;
        String value=endpoint.substring(pos+1);
        if(!value.matches("[1-9][0-9]{0,4}")||Integer.parseInt(value)>65535)
            throw new IllegalArgumentException("Use a port from 1 to 65535");
        return Integer.parseInt(value);
    }
    static boolean endpoint(String text){
        try{endpointHost(text);endpointPort(text);return true;}
        catch(IllegalArgumentException e){return false;}
    }
    static final int MAX_HOST=253,MAX_ENDPOINT=MAX_HOST+1+5;
    static boolean host(String name){
        if(name.length()<3||name.length()>MAX_HOST)return false;
        for(String label:name.split("[.]",-1))
            if(!label.matches("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?"))return false;
        return true;
    }
    // Never accept internal direct-contact or TGIF selectors in a talkgroup field.
    static boolean group(String text){
        if(!text.matches("[0-9]{1,8}"))return false;
        int n=Integer.parseInt(text);
        return n>0&&n<Destination.PRIVATE;
    }
}
