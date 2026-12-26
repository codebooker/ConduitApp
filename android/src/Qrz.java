package local.relay.voice;
import java.io.*;
import java.net.*;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

final class Qrz {
    static boolean hasBand(String band){return band!=null&&!band.trim().isEmpty();}
    static String send(String key,String record)throws Exception{
        if(record==null||!record.endsWith("<EOR>"))throw new IllegalArgumentException("Missing contact");
        if(!record.matches(".*<BAND:[1-9][0-9]*>[0-9]+(\\.[0-9]+)?(M|CM|MM)<.*"))
            return "QRZ requires the radio band used for this contact. Nothing was sent.";
        return request(key,record).message;
    }
    static final class Reply {
        final boolean access;
        final String message;
        Reply(boolean access,String message){this.access=access;this.message=message;}
    }
    static Reply status(String key)throws Exception{return request(key,null);}
    static Reply reply(int http,Map<String,String> fields,boolean checking,String key){
        String code=fields.get("RESULT");
        if(http!=200)return new Reply(false,error(http,code));
        return new Reply(checking&&"OK".equals(code),result(fields,checking).replace(key,"[hidden]"));
    }
    static String body(String key,String record)throws Exception{
        return "KEY="+URLEncoder.encode(key,"UTF-8")+(record==null?"&ACTION=STATUS":"&ACTION=INSERT&ADIF="+URLEncoder.encode(record,"UTF-8"));
    }
    static String result(Map<String,String> fields,boolean check){
        String code=fields.get("RESULT");
        if("AUTH".equals(code))return "Check your logbook key and QRZ subscription.";
        if(check)return "OK".equals(code)?"Access verified. No contact was sent.":"Access failed. Check your logbook key and subscription.";
        if("OK".equals(code)&&"1".equals(fields.get("COUNT")))return "OK";
        if("FAIL".equals(code)){
            String reason=fields.getOrDefault("REASON","Check your logbook");
            if(reason.toLowerCase(Locale.ROOT).contains("unable to add qso to database"))
                return "QRZ couldn’t save the contact and didn’t identify a specific field. Check your online log for an existing entry, then verify both call signs, UTC time and band before retrying.";
            return "QRZ declined the entry • "+reason;
        }
        return "Upload uncertain. Check QRZ before retrying.";
    }
    static String error(int http,String code){
        if(http==403||"AUTH".equals(code))return "QRZ denied access (HTTP "+http+"). Direct uploads need a subscription and the key for this logbook. Check QRZ before retrying or export from Contacts.";
        return "QRZ HTTP "+http+" • Check your logbook before retrying.";
    }
    private static Reply request(String key,String record)throws Exception{
        HttpsURLConnection c=(HttpsURLConnection)new URL("https://logbook.qrz.com/api").openConnection();
        try{
            c.setConnectTimeout(10000);c.setReadTimeout(18000);c.setInstanceFollowRedirects(false);
            c.setRequestMethod("POST");c.setDoOutput(true);
            c.setRequestProperty("User-Agent","Relay-Android/0.173.0");
            c.setRequestProperty("Content-Type","application/x-www-form-urlencoded");
            byte[] data=body(key,record).getBytes("UTF-8");
            c.setFixedLengthStreamingMode(data.length);
            try(OutputStream out=c.getOutputStream()){out.write(data);}
            int http=c.getResponseCode();
            InputStream stream=http==200?c.getInputStream():c.getErrorStream();
            if(stream==null)return new Reply(false,error(http,null));
            Map<String,String> fields=new HashMap<>();
            try(BufferedReader r=new BufferedReader(new InputStreamReader(stream,"UTF-8"))){
                for(String line;(line=r.readLine())!=null;)for(String entry:line.trim().split("&")){
                    String[] kv=entry.split("=",2);
                    if(kv.length==2&&kv[0].matches("RESULT|COUNT|REASON"))
                        fields.put(kv[0],URLDecoder.decode(kv[1],"UTF-8"));
                }
            }
            return reply(http,fields,record==null,key);
        }finally{c.disconnect();}
    }
}
