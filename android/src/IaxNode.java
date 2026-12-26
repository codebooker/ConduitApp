package local.relay.voice;

/** An operator-supplied route. Credentials never form part of the destination label. */
final class IaxNode {
    final String host,user,extension,context;
    final int port,destination;
    final java.net.InetAddress literal;
    String endpoint(){return (literal==null?host:"["+host+"]")+":"+port;}
    final AslRoute.Access portal;
    final NodeLease.Registry registry;
    IaxNode(int destination,NodeLease.Registry registry){
        if(!Destination.node(destination)||registry==null||!registry.number().matches("[1-9][0-9]{3,6}"))
            throw new IllegalArgumentException("Check assigned node number");
        this.registry=registry;this.destination=destination;portal=null;
        extension=Destination.target(destination).substring(5);user="radio";context="radio-secure";
        literal=null;host=AslRoute.name(extension);port=0;
    }
    IaxNode(int destination,AslRoute.Access portal){
        if(!Destination.asl(destination)||portal==null)throw new IllegalArgumentException();
        registry=null;this.portal=portal;this.destination=destination;
        literal=null;host=AslRoute.name(Destination.target(destination).substring(4));port=0;
        user="allstar-public";extension="s";context="allstar-public";
    }
    IaxNode(int destination,String endpoint,String user,String extension,String context){
        if(!Destination.iax(destination))throw new IllegalArgumentException("Check IAX node");
        registry=null;portal=null;this.destination=destination;
        if(endpoint.startsWith("[")){
            int end=endpoint.indexOf(']');
            if(end<2||end+1<endpoint.length()&&endpoint.charAt(end+1)!=':')
                throw new IllegalArgumentException("Use [IPv6] or [IPv6]:port");
            host=endpoint.substring(1,end);
            literal=LoginInput.ipv6(host);
            port=end+1==endpoint.length()?4569:LoginInput.endpointPort(endpoint.substring(end+1));
        }else{
            if(!LoginInput.endpoint(endpoint))throw new IllegalArgumentException("Check IAX node and server");
            literal=null;host=LoginInput.endpointHost(endpoint);
            port=endpoint.contains(":")?LoginInput.endpointPort(endpoint):4569;
        }
        this.user=user;this.extension=extension;this.context=context;
        if(!user.matches("[a-zA-Z0-9_.@-]{1,80}")||!extension.matches("[a-zA-Z0-9_.-]{1,64}")||
           !context.matches("[a-zA-Z0-9_.-]{0,64}"))throw new IllegalArgumentException("Check IAX username, extension and context");
    }
}
