package local.relay.voice;
import java.net.*;
import java.nio.channels.*;
public class IaxFamilyTest {
 public static void main(String[] args)throws Exception{
  InetAddress a=InetAddress.getByName("::1"),b=InetAddress.getByName("127.0.0.1");
  IaxLinkTest test=new IaxLinkTest(true);
  test.expectFailure=true;
  IaxLink link=test.master.iax;
  try(DatagramChannel channel=DatagramChannel.open(StandardProtocolFamily.INET)){
   link.run(channel::socket,s->{throw new AssertionError();},h->new InetAddress[]{a,b});
   assert link.canAdvance():test.problem;
   assert !channel.isOpen();
   System.out.println("PASS IPv4-only channel rejects IPv6 before signaling and permits next address");
  }
 }
}
