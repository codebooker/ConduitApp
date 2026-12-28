package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import static local.relay.voice.IaxCallTest.*;
import static local.relay.voice.IaxFrame.*;

final class AslRouteTest {
    static byte[] response(int port,int pointer)throws IOException{
        byte[] query=AslRoute.request("12345");
        assert query[12]==4&&query[17]==4&&query[22]==5;
        query[2]=(byte)129;query[3]=(byte)128;query[7]=1;
        ByteArrayOutputStream raw=new ByteArrayOutputStream();
        raw.write(query);
        DataOutputStream out=new DataOutputStream(raw);
        out.writeShort(0xc00c);out.writeShort(33);out.writeShort(1);out.writeInt(30);out.writeShort(8);
        out.writeShort(10);out.writeShort(10);out.writeShort(port);out.writeShort(0xc000|pointer);
        return raw.toByteArray();
    }
    static void handshake(boolean reject)throws Exception{
        IaxCallTest test=new IaxCallTest();
        IaxCall call=new IaxCall(321,"K1XYZ","allstar-public","s","allstar-public",ascii("allstar"),false,test);
        test.call=call;
        String token="01234567".concat("89abcdef").repeat(4); // Synthetic 64-digit test value.
        AslRoute route=new AslRoute(InetAddress.getByAddress(new byte[]{(byte)192,0,2,1}),4569,ascii(token));
        denied(()->call.appAuth("12345",ascii("bad")));
        byte[] key=route.take();call.appAuth("12345",key);Arrays.fill(key,(byte)0);
        denied(()->route.take());call.start(0);
        IaxFrame request=test.last();
        assert Arrays.equals(request.field(4),ascii(token+"/K1XYZ"));
        assert Arrays.equals(request.field(2),ascii("12345"))&&Arrays.equals(request.field(1),ascii("s"));
        assert Arrays.equals(request.field(5),ascii("allstar-public"))&&Arrays.equals(request.field(5),request.field(6));
        test.from(0,1,IAX,CALLTOKEN,1,new Elements().text(54,"synthetic").bytes());
        assert Arrays.equals(test.last().field(4),request.field(4));
        test.from(0,1,IAX,AUTHREQ,10,new Elements().number(14,2,2).text(15,"nonce").bytes());
        assert test.last().command(AUTHREP)&&test.last().field(4)==null&&test.last().field(7)==null;
        test.from(1,2,IAX,ACCEPT,15,new Elements().number(9,4,4).bytes());
        test.from(2,2,CONTROL,ANSWER,30,EMPTY);
        call.tick(1030);
        assert !call.canKey(1030)&&test.codec==null;
        if(reject){
            denied(()->test.from(3,2,IAX,HANGUP,1040,EMPTY));call.tick(2000);
            assert call.state()==IaxCall.State.CLOSED&&test.codec==null;
        }else{
            call.tick(1630);assert test.codec==IaxCodec.ULAW&&call.canKey(1630);
            call.disconnect(1800);
        }
        assert test.sent.stream().noneMatch(f->f.type==VOICE||f.type==CONTROL);
    }
    public static void main(String[] args)throws Exception{
        byte[] valid=response(4568,22);
        AslRoute.Target result=AslRoute.parse("12345",valid);
        assert result.port==4568&&result.host.equals("12345.nodes.allstarlink.org");
        for(int n=0;n<valid.length;n++){
            byte[] partial=Arrays.copyOf(valid,n);
            denied(()->AslRoute.parse("12345",partial));
        }
        denied(()->AslRoute.parse("12346",valid));
        denied(()->AslRoute.parse("12345",response(0,22)));
        denied(()->AslRoute.parse("12345",response(4569,12)));
        denied(()->AslRoute.parse("12345",response(4569,valid.length-2)));
        for(String ip:new String[]{"127.0.0.1","10.0.0.1","169.254.0.1","0.0.0.0","192.168.1.1","100.64.0.1","239.2.3.4"})
            assert !AslRoute.usable(InetAddress.getByName(ip));
        int n=QuickTune.parse("ASL 12345");
        assert n==Destination.aslCode("12345")&&n==QuickTune.parse("AllStarLink 12345")&&n!=QuickTune.parse("IAX 12345");
        assert Destination.target(n).equals("ASL 12345")&&QuickTune.retryMode(n)==QuickTune.Mode.ASL;
        assert new FavoriteDraft(n,"").initial==11&&Destination.favorite(n);
        assert QuickTune.parse("ASL 123")==0&&QuickTune.parse("12345")==12345;
        assert QuickTune.parse("wt12345")==n&&QuickTune.parse(" WT 12345 ")==n;
        assert QuickTune.suggest("WT 12345")==QuickTune.Mode.ASL&&QuickTune.preview(n).contains("AppAuth");
        assert QuickTune.parse("WT 12345",QuickTune.Mode.NODE)==0&&QuickTune.parse("WT 12345",QuickTune.Mode.IAX)==0;
        assert QuickTune.parse("WT 123")==0&&QuickTune.parse("WT 00000")==0&&QuickTune.parse("WT NODE 12345")==0;
        handshake(true);handshake(false);
        for(String node:new String[]{"27339","12345"}){
            IaxCallTest test=new IaxCallTest();
            test.call=new IaxCall(321,"K1XYZ","allstar-public","s","allstar-public",ascii("allstar"),false,test);
            test.call.appAuth(node,ascii("0123456789abcdef".repeat(4)));test.call.start(0);
            try{test.from(0,1,IAX,REJECT,1,EMPTY);throw new AssertionError();}
            catch(IOException refusal){
                assert refusal.getMessage().startsWith("IAX "):refusal.getMessage();assert refusal.getMessage().contains(node);
                assert refusal.getMessage().contains("598529")==node.equals("27339");
            }
        }
        System.out.println("PASS ASL DNS SRV, invalid routes and truncations, one-use credentials, public IAX signaling, delayed rejection and favorite isolation");
    }
}
