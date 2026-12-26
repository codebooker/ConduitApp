package local.relay.voice;

import java.nio.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** One station-bound profile. Direct mode never stores a proxy password. */
final class EchoAccount implements AutoCloseable {
    final EchoRoute.Mode mode;
    final String endpoint;
    final InetSocketAddress trusted;
    // Parse only numeric, unscoped IPv6 here. Hostnames must stay unresolved
    // until the network worker can perform a cancellable lookup on its route.
    private static InetSocketAddress proxyAddress(String text){
        if(!text.startsWith("[")){
            if(!LoginInput.endpoint(text))throw new IllegalArgumentException("Check proxy host and port");
            return InetSocketAddress.createUnresolved(LoginInput.endpointHost(text),
                text.contains(":")?LoginInput.endpointPort(text):8100);
        }
        int end=text.indexOf(']');
        if(end>1&&(end==text.length()-1||text.charAt(end+1)==':')){
            String literal=text.substring(1,end);
            int port=end==text.length()-1?8100:LoginInput.endpointPort(text.substring(end));
            return new InetSocketAddress(LoginInput.ipv6(literal),port);
        }
        throw new IllegalArgumentException("Use an IPv6 proxy like [2001:db8::1]:8100");
    }
    final byte[] password,proxy;
    private static void check(byte[] value,int max,String label){
        if(value==null||value.length<1||value.length>max)throw new IllegalArgumentException("Check "+label);
        for(byte b:value)if(b<32||b>126)throw new IllegalArgumentException("Use printable ASCII for "+label);
    }
    EchoAccount(EchoRoute.Mode mode,String address,byte[] secret,byte[] token){
        this.mode=mode;
        check(secret,128,"EchoLink password");
        endpoint=mode==EchoRoute.Mode.DIRECT?"":address.trim();
        trusted=mode==EchoRoute.Mode.DIRECT?null:proxyAddress(endpoint);
        if(trusted!=null)check(token,255,"proxy password");
        password=secret.clone();proxy=endpoint.isEmpty()?new byte[0]:token.clone();
    }
    byte[] encode(){
        byte[] host=endpoint.getBytes(StandardCharsets.US_ASCII);
        return ByteBuffer.allocate(5+host.length+password.length+proxy.length)
            .put((byte)mode.ordinal()).putShort((short)host.length).put(host)
            .put((byte)password.length).put(password).put((byte)proxy.length).put(proxy).array();
    }
    static EchoAccount decode(byte[] data){
        ByteBuffer in=ByteBuffer.wrap(data);
        EchoRoute.Mode mode=EchoRoute.Mode.values()[in.get()&255];
        byte[] host=new byte[in.getShort()&65535];in.get(host);
        byte[] login=new byte[in.get()&255],token=null;
        try{
            in.get(login);token=new byte[in.get()&255];in.get(token);
            if(in.hasRemaining())throw new IllegalArgumentException();
            return new EchoAccount(mode,new String(host,StandardCharsets.US_ASCII),login,token);
        }finally{Arrays.fill(login,(byte)0);if(token!=null)Arrays.fill(token,(byte)0);}
    }
    public void close(){Arrays.fill(password,(byte)0);Arrays.fill(proxy,(byte)0);}
}
