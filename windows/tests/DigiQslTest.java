package local.relay.voice;

import org.json.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.*;

public class DigiQslTest {
    public static void main(String[] args)throws Exception {
        String token="ab".repeat(32);
        assert !DigiQsl.valid(token+"\n");
        assert DigiQsl.scan("CONDUIT-WRL1:"+token).isEmpty();
        assert DigiQsl.scan(DigiQsl.PREFIX+token).equals(token);
        var bits=new QRCodeWriter().encode(DigiQsl.PREFIX+token,BarcodeFormat.QR_CODE,390,390);
        int[] rgb=new int[390*390];
        for(int i=0;i<rgb.length;i++)rgb[i]=bits.get(i%390,i/390)?0:0xffffff;
        var image=new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(390,390,rgb)));
        assert DigiQsl.scan(new QRCodeReader().decode(image).getText()).equals(token);
        DigiQsl.Transport me=(path,body)->{assert path.equals("me")&&body==null;return new JSONObject().put("callsign","N0ABC");};
        DigiQsl.check(me,"N0ABC");
        try{DigiQsl.check(me,"K1XYZ");throw new AssertionError();}catch(DigiQsl.Problem expected){}
        var contact=new JSONObject().put("mine","N0ABC").put("peer","K1XYZ").put("time",1700000000000L)
            .put("band","70CM").put("target","TG 91").put("saved",true);
        String adif=DigiQsl.record(contact,"N0ABC");
        assert adif.contains("<STATION_CALLSIGN:5>N0ABC")&&adif.contains("<CALL:5>K1XYZ")&&adif.endsWith("<EOR>");
        assert DigiQsl.withReport(adif,null).endsWith("<RST_SENT:2>59<EOR>");
        assert DigiQsl.withReport(adif,"57").endsWith("<RST_SENT:2>57<EOR>");
        assert DigiQsl.withReport(adif,"").equals(adif);
        assert DigiQsl.withReport(adif,"59").endsWith("<RST_SENT:2>59<EOR>");
        assert DigiQsl.withReport(adif,"99").equals(adif);
        var legacy=new JSONObject(contact.toString()).put("target","M17-M17 C").put("wrlSent","verified");
        legacy.remove("band");
        assert DigiQsl.needsBand(legacy);
        var repaired=DigiQsl.withBand(legacy,"70CM");
        assert !legacy.has("band")&&repaired.getString("wrlSent").equals("verified");
        String retry=DigiQsl.withReport(DigiQsl.record(repaired,"N0ABC"),DigiQsl.DEFAULT_RS);
        assert retry.contains("<BAND:4>70CM")&&retry.contains("<SUBMODE:3>M17")&&retry.contains("<RST_SENT:2>59");
        try{DigiQsl.withBand(repaired,"2M");throw new AssertionError();}catch(DigiQsl.Problem expected){}
        try{DigiQsl.withBand(legacy,"");throw new AssertionError();}catch(DigiQsl.Problem expected){}
        contact.put("saved",false);
        try{DigiQsl.record(contact,"N0ABC");throw new AssertionError();}catch(DigiQsl.Problem expected){}
        JSONObject result=new JSONObject().put("status","created").put("qsoId","q");
        JSONObject data=new JSONObject().put("results",new JSONArray().put(result));
        assert DigiQsl.submit((path,body)->{
            assert path.equals("qsos")&&!body.getBoolean("send")&&body.getString("adif").equals(adif);
            return data;
        },adif,false).label.equals("Logged");
        DigiQsl.Transport post=(path,body)->{assert body.getBoolean("send");return data;};
        JSONObject send=new JSONObject().put("status","queued").put("sendId","abc");
        result.put("status","duplicate").put("send",send);
        assert DigiQsl.submit(post,adif,true).id.equals("abc");
        send.put("status","refused").put("reason","noEmail");
        assert DigiQsl.submit(post,adif,true).label.equals("Logged · no email on file");
        send.put("reason","c18.send.card_needs");
        assert DigiQsl.submit(post,adif,true).label.contains("check RST");
        assert DigiQsl.refresh((path,body)->{
            assert body==null;
            return new JSONObject().put("sends",new JSONArray().put(new JSONObject().put("sendId","abc")
                .put("state",path.equals("sends")?"queued":"sent"))).put("nextCursor",path.equals("sends")?"next":"");
        },"abc").label.equals("Card sent");
        assert DigiQsl.refresh((path,body)->new JSONObject().put("sends",new JSONArray().put(
            new JSONObject().put("sendId","abc").put("state","failed").put("reason","bounce"))),
            "abc").label.equals("Card failed · email bounced");
        result.put("status","rejected");
        try{DigiQsl.submit(post,adif,true);throw new AssertionError();}catch(DigiQsl.Problem expected){}
        System.out.println("PASS DigiQSL QR, account, ADIF, draft, duplicate, refusal, delivery and rejection");
    }
}
