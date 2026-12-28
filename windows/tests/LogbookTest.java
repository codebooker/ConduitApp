package local.relay.voice;
import java.io.*;
import java.util.*;
import org.json.*;

public class LogbookTest {
    static final String call="N0ABC",book=UUID.randomUUID().toString();
    static JSONObject row(String peer,long when){
        return new JSONObject().put("id",UUID.randomUUID().toString()).put("time",when).put("mine",call)
            .put("peer",peer).put("target","TG 91").put("band","70CM").put("saved",true);
    }
    static JSONObject page(JSONArray rows,String cursor){
        return new JSONObject().put("data",rows).put("meta",new JSONObject().put("nextCursor",cursor));
    }
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        byte[] plain=LocalExchange.nonce(40),expected=plain.clone();
        byte[] sealed=Vault.change("test-slot",plain,true);
        assert Arrays.equals(plain,new byte[40]);
        try{Vault.change("another-slot",sealed.clone(),false);throw new AssertionError();}catch(IOException expectedFailure){}
        assert Arrays.equals(Vault.change("test-slot",sealed,false),expected);
        for(int i=0;i<8;i++)assert QrzDelivery.eligible((i&1)!=0,(i&2)!=0,(i&4)!=0,"saved",call,call,"K1ABC","70CM")==(i==1);
        assert !QrzDelivery.eligible(true,false,false,"saved",call,"N2ABC","K1ABC","70CM");
        assert !QrzDelivery.eligible(true,false,false,"saved",call,call,"K1ABC","");
        var existing=row("K1ABC",1700000000000L);var incoming=row("K2ABC",1700001000000L);
        var send=row("K3ABC",1700002000000L);var skip=row("K4ABC",1700003000000L).put("imported",true);
        var radio=row("K5ABC",1700004000000L).put("radio",true);
        var collision=row("K6ABC",1700005000000L);
        var unrelated=WrlContact.create(collision,book);unrelated.remove("notes");
        var local=List.of(existing,send,skip,radio,collision);
        int[] requests={0};
        WrlApi.Request fake=(path,payload)->{
            int step=requests[0]++;
            if(step==0)return page(new JSONArray().put(WrlContact.create(existing,book)).put(unrelated),"abc");
            if(step==1){assert path.contains("cursor=abc");return page(new JSONArray().put(WrlContact.create(incoming,book)),"");}
            assert step==2&&payload.getString("call").equals("K3ABC");
            return new JSONObject().put("data",payload);
        };
        var result=LogSync.run(fake,call,book,local,true);
        assert requests[0]==3&&result.incoming().size()==1&&result.sent()==1&&result.conflicts()==1&&result.review().size()==1&&result.matched().size()==2;
        requests[0]=0;LogSync.run(fake,call,book,local,false);assert requests[0]==2;
        try{
            LogSync.run((path,payload)->{assert payload==null;return page(new JSONArray(),"loop");},call,book,local,true);
            throw new AssertionError();
        }catch(WrlApi.Incomplete expectedFailure){}
        System.out.println("PASS Windows key protection, manual QRZ eligibility, WRL pages, imports, duplicate guards and incomplete pulls");
    }
}
