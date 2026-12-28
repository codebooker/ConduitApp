package local.relay.voice;

import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

public class DeviceSyncTest {
    static final String CALL="N0ABC";
    static byte[] sample()throws Exception{
        var copy=new DeviceCopy(CALL);
        copy.dmr=1234567;copy.nxdn=456;copy.selected=91;
        copy.favorites.put(91,"World");copy.favorites.put(3100,"USA");
        copy.contacts.add(new JSONObject().put("mine",CALL).put("peer","K1ABC")
            .put("target","USA · 3100").put("id",UUID.randomUUID().toString())
            .put("time",1700000000000L).put("band","70CM"));
        copy.grids.put("K1ABC","FN31");
        return copy.encode();
    }
    static void exchange(boolean sending,boolean badPin,boolean refuse,boolean wrongDirection)throws Exception{
        byte[] base=sample();
        if(!sending)assert Arrays.equals(base,SetupChannel.windowsPacket(Arrays.copyOfRange(base,4,base.length-2)));
        exchange(sending,badPin,refuse,wrongDirection,base);
    }
    static void exchange(boolean sending,boolean badPin,boolean refuse,boolean wrongDirection,byte[] expected)throws Exception{
        var server=new SetupChannel(null);
        var ticket=new LocalExchange.Ticket(InetAddress.getByName("192.168.12.34"),54321,LocalExchange.nonce(32));
        var image=DeviceSync.qr(DeviceSync.code(ticket,server,CALL,sending));
        var source=new RGBLuminanceSource(300,300,image.getRGB(0,0,300,300,null,0,300));
        String raw=new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),Map.of(DecodeHintType.PURE_BARCODE,true)).getText();
        String[] parts=raw.split(":");
        assert parts.length==6&&parts[0].equals(sending?"CONDUIT2":"CONDUIT3")&&parts[5].equals(CALL);
        var scan=new SetupChannel.Scan(raw,!sending);
        assert scan.call.equals(CALL);
        try{new SetupChannel.Scan(raw,sending);throw new AssertionError("Reversed QR role accepted");}catch(IOException correct){}
        var parsed=scan.ticket;
        byte[] pin=Base64.getUrlDecoder().decode(parts[4]);
        if(badPin)pin[0]^=1;
        var phone=badPin?new SetupChannel(pin):scan.channel;
        byte[] data=expected.clone();
        String[] digits=new String[2];
        boolean[] exported={false};
        try(var listener=new ServerSocket(0,1,InetAddress.getLoopbackAddress());
            var client=new Socket(listener.getInetAddress(),listener.getLocalPort());var host=listener.accept()){
            var future=new FutureTask<byte[]>(()->{
                try(host){
                    return server.move(host,true,sending,ticket.secret,CALL,d->{
                        digits[0]=d;if(refuse&&sending)throw new IOException();
                    },()->{assert sending;exported[0]=true;return data;});
                }
            });
            Thread.ofVirtual().start(future);
            try(client){
                byte[] phoneResult=phone.move(client,false,wrongDirection?sending:!sending,parsed.secret,CALL,d->{
                    digits[1]=d;if(refuse&&!sending)throw new IOException();
                },()->{assert !sending;exported[0]=true;return data;});
                byte[] pcResult=future.get(4,TimeUnit.SECONDS);
                assert !refuse&&!badPin&&!wrongDirection&&digits[0].equals(digits[1])&&digits[0].matches("[0-9]{6}");
                byte[] received=sending?phoneResult:pcResult;
                assert Arrays.equals(received,expected)&&Arrays.equals(data,new byte[data.length]);
                var copy=DeviceCopy.decode(received,CALL);
                assert copy.contacts.size()==1&&copy.contacts.getFirst().getString("grid").equals("FN31");
                assert copy.dmr==1234567&&copy.nxdn==456&&copy.favorites.size()==2;
            }catch(IOException|java.security.GeneralSecurityException|ExecutionException failure){
                if(!badPin&&!refuse&&!wrongDirection)throw failure;
                try{future.get(4,TimeUnit.SECONDS);throw new AssertionError();}catch(ExecutionException expectedFailure){}
                assert !exported[0];
            }
        }
    }
    public static void main(String[] args)throws Exception{
        String fixture="CONDUIT3:192.168.12.34:54321:"+"A".repeat(43)+":"+"B".repeat(43)+":N0ABC";
        var image=DeviceSync.qr(fixture);
        var source=new RGBLuminanceSource(300,300,image.getRGB(0,0,300,300,null,0,300));
        assert new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source))).getText().equals(fixture);
        for(boolean sending:new boolean[]{false,true}){
            exchange(sending,false,false,false);exchange(sending,true,false,false);
            exchange(sending,false,true,false);exchange(sending,false,false,true);
        }
        try{DeviceCopy.decode(sample(),"K2XYZ");throw new AssertionError();}catch(IOException expected){}
        byte[] data=sample();data[data.length-1]=1;
        try{DeviceCopy.decode(data,CALL);throw new AssertionError();}catch(IOException expected){}
        System.out.println("PASS QR decoding, encrypted transfers both ways, mismatched roles, bad pins, refusal and malformed setup");
    }
}
