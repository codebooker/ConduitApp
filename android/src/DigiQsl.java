package local.relay.voice;

import java.io.*;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.util.concurrent.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** One station's token per request. Never follow redirects or display server bodies. */
final class DigiQsl {
    static final String PREFIX="CONDUIT-DIGIQSL1:";
    static final ExecutorService worker=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"DigiQSL");t.setDaemon(true);return t;
    });
    static boolean valid(String token){return token!=null&&token.matches("[A-Za-z0-9._~+/=-]{12,1200}");}
    static String scan(String text){
        if(!text.startsWith(PREFIX))return "";
        String value=text.substring(PREFIX.length());
        return valid(value)?value:"";
    }
    static class Problem extends IOException { Problem(String message){super(message);} }
    static String error(Exception e){
        return e instanceof Problem?e.getMessage():"Check DigiQSL before retrying";
    }
    interface Transport {JSONObject request(String path,JSONObject body)throws Exception;}
    static Transport live(String key){
        return (path,body)->{
            if(!valid(key))throw new Problem("Check API token");
            HttpsURLConnection c=(HttpsURLConnection)new URL("https://digiqsl.com/api/v1/"+path).openConnection();
            try{
                c.setInstanceFollowRedirects(false);c.setUseCaches(false);
                c.setConnectTimeout(10000);c.setReadTimeout(20000);
                c.setRequestProperty("Authorization","Bearer "+key);
                c.setRequestProperty("Accept","application/json");
                if(body!=null){
                    byte[] bytes=body.toString().getBytes(UTF_8);
                    c.setRequestMethod("POST");c.setDoOutput(true);c.setFixedLengthStreamingMode(bytes.length);
                    c.setRequestProperty("Content-Type","application/json; charset=utf-8");
                    try(OutputStream out=c.getOutputStream()){out.write(bytes);}
                }
                int code=c.getResponseCode();
                if(code==401)throw new Problem("Check API token");
                if(code==403)throw new Problem("Check Premium or Founder access");
                if(code==409||code==429)throw new Problem("DigiQSL busy or limited. Retry later");
                if(code<200||code>=300)throw new Problem("Check DigiQSL before retrying");
                ByteArrayOutputStream raw=new ByteArrayOutputStream();
                try(InputStream in=c.getInputStream()){
                    byte[] buf=new byte[8192];int n;
                    while((n=in.read(buf))!=-1){
                        if(raw.size()+n>2097152)throw new IOException();
                        raw.write(buf,0,n);
                    }
                }
                JSONObject reply=new JSONObject(new String(raw.toByteArray(),UTF_8));
                if(!reply.getBoolean("success"))throw new IOException();
                return reply.getJSONObject("data");
            }finally{c.disconnect();}
        };
    }
    static void check(Transport t,String call)throws Exception{
        if(!Contact.valid(call)||!call.equalsIgnoreCase(t.request("me",null).getString("callsign")))
            throw new Problem("Token does not match this station");
    }
    static String receipt(JSONObject row){
        StringBuilder identity=new StringBuilder();
        for(String key:new String[]{"id","mine","peer","target","time","band","radio"})
            identity.append(row.optString(key)).append('\0');
        return "d."+java.util.UUID.nameUUIDFromBytes(identity.toString().getBytes(UTF_8));
    }
    static final String DEFAULT_RS="59";
    static String[] reports(){
        String[] values=new String[46];values[0]="Leave blank";
        int i=1;
        for(int r=5;r>=1;r--)for(int s=9;s>=1;s--)values[i++]=""+r+s;
        return values;
    }
    static String withReport(String adif,String rs){
        if(rs==null)rs=DEFAULT_RS;
        if(!rs.matches("[1-5][1-9]")||!adif.endsWith("<EOR>"))return adif;
        return adif.substring(0,adif.length()-5)+"<RST_SENT:2>"+rs+"<EOR>";
    }
    static String[] bands(){
        return java.util.Arrays.stream(Bands.OPTIONS).filter(b->!b.isEmpty()).toArray(String[]::new);
    }
    static boolean needsBand(JSONObject row){
        String band=row.optString("band","");
        return band.isEmpty()||!java.util.Arrays.asList(Bands.OPTIONS).contains(band);
    }
    // Make a copy so cancellation or a failed write cannot modify the original.
    static JSONObject withBand(JSONObject row,String band)throws Exception{
        if(!needsBand(row)||!java.util.Arrays.asList(bands()).contains(band))
            throw new Problem("Check the contact band");
        return new JSONObject(row.toString()).put("band",band);
    }
    static String record(JSONObject row,String call)throws Exception{
        if(!Contact.valid(call)||!row.optBoolean("saved")||!row.optString("mine").equals(call)
                ||row.optLong("time")<=0||row.optString("target").isEmpty()||!Contact.valid(row.optString("peer"))
                ||call.equals(row.optString("peer")))throw new Problem("Check station and contact");
        if(needsBand(row))throw new Problem("Choose a logbook band");
        String target=row.getString("target");
        if(!target.matches("[ -~]{1,128}")||target.contains("<")||target.contains(">"))
            throw new Problem("Check destination");
        return Contact.adif(call,row.getString("peer"),target,row.getLong("time"),row.optString("band"),row.optBoolean("radio"));
    }
    static final class Result {
        final String label,id;
        Result(String label,String id){this.label=label;this.id=id;}
    }
    static Result submit(Transport t,String adif,boolean card)throws Exception{
        JSONObject data=t.request("qsos",new JSONObject().put("adif",adif).put("send",card));
        JSONArray rows=data.getJSONArray("results");
        if(rows.length()!=1)throw new IOException();
        JSONObject row=rows.getJSONObject(0);
        String status=row.getString("status");
        if("rejected".equals(status))throw new Problem("QSO rejected. Check band, mode and station");
        if(!("created".equals(status)||"duplicate".equals(status))||row.getString("qsoId").isEmpty())throw new IOException();
        if(!card)return new Result("Logged","");
        JSONObject sent=row.getJSONObject("send");
        if("queued".equals(sent.getString("status"))&&!sent.optString("sendId").isEmpty())
            return new Result("Card queued",sent.getString("sendId"));
        if(!"refused".equals(sent.getString("status")))throw new IOException();
        String reason;
        switch(sent.getString("reason")){
            case "already_sent":case "not_unsent":reason="already handled";break;
            case "noEmail":reason="no email on file";break;
            case "no_own_background":case "own_picture_missing":case "card_not_saved":case "OWN_BACKGROUND_REQUIRED":
            case "CARD_REVIEW_REQUIRED":reason="check card design";break;
            case "limit":case "QSL_DAILY_QUOTA_EXCEEDED":reason="card limit reached";break;
            case "RECIPIENT_SUPPRESSED":reason="address unavailable";break;
            case "c18.send.card_needs":reason="missing contact field (check RST)";break;
            case "c18.send.missing_fields":reason="missing card field (check RST)";break;
            case "c18.send.missing_details":reason="missing card details";break;
            case "c18.send.card_power":reason="check station power";break;
            case "no_station":reason="set up a sender station";break;
            case "skip":reason="contact skipped by DigiQSL";break;
            case "suppressed":reason="email suppressed";break;
            case "noMailServer":reason="no recipient mail server";break;
            case "c18.send.no_mail_domain":reason="missing email domain";break;
            case "c18.email_format_invalid":reason="invalid email address";break;
            case "DESIGN_LOCKED":reason="design unavailable on this plan";break;
            case "DESIGN_UNAVAILABLE":reason="design unavailable";break;
            case "paused":reason="sending paused after bounces";break;
            case "failed":reason="send failed";break;
            case "c18.send.submit_failed":reason="submission failed";break;
            case "c18.send.queue_failed":reason="queue failed";break;
            case "c18.send.to_yourself":reason="cannot send to yourself";break;
            case "c18.send.placeholder_callsign":reason="placeholder call sign";break;
            case "request_cap":reason="request limit reached";break;
            case "same_card":reason="card covered by another entry";break;
            default:reason="check card in DigiQSL";
        }
        return new Result("Logged · "+reason,"");
    }
    static Result refresh(Transport t,String id)throws Exception{
        String path="sends",last=null;
        for(int page=0;page<10;page++){
            JSONObject data=t.request(path,null);
            JSONArray sends=data.getJSONArray("sends");
            for(int i=0;i<sends.length();i++){
                JSONObject item=sends.getJSONObject(i);
                if(id.equals(item.getString("sendId"))){
                    switch(item.getString("state")){
                        case "sent":last="Card sent";break;
                        case "failed":
                            String detail;
                            switch(item.optString("reason")){
                                case "bounce":detail="email bounced";break;
                                case "reject":detail="mail service refused delivery";break;
                                case "spam":detail="marked as spam";break;
                                default:detail="delivery unsuccessful";
                            }
                            last="Card failed · "+detail;break;
                        case "withdrawn":last="Card withdrawn";break;
                        case "queued":last="Card queued";break;
                    }
                }
            }
            String cursor=data.isNull("nextCursor")?"":data.optString("nextCursor");
            if(cursor.isEmpty()||sends.length()==0)break;
            path="sends?cursor="+java.net.URLEncoder.encode(cursor,"UTF-8");
        }
        if(last==null)throw new Problem("No card update yet");
        return new Result(last,id);
    }
}
