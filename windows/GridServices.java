package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.regex.*;
import java.util.function.BooleanSupplier;
import javax.net.ssl.HttpsURLConnection;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.swing.*;
import org.json.JSONObject;
import static java.nio.charset.StandardCharsets.UTF_8;

// Called on the single grid worker. No directory credentials travel with Device Sync.
final class GridServices {
    static final String BOOK="https://logbook.qrz.com/api",XML="https://xmldata.qrz.com/xml/current/";
    static final String HQ="https://www.hamqth.com/api/v2/callbook/";
    interface Transport{String request(String url,String form,String bearer)throws Exception;}
    Transport transport=GridServices::request;
    String session="",owner="";
    long loginRetry;
    // One lookup at a time on the grid worker. Never retain street addresses.
    String place="";
    boolean fromLog;
    static String place(String city,String region,String country){
        var parts=new ArrayList<String>();
        for(String raw:new String[]{city,region,country}){
            String part=raw.strip().replaceAll("\\s+"," ");
            if(part.length()>80||part.matches("(?i)unknown|null|none|n/?a|private|redacted|hidden|[-.]+")
                ||!part.matches("[\\p{L}\\p{M}\\p{N} .,’'()&/–-]+")||parts.stream().anyMatch(part::equalsIgnoreCase))continue;
            parts.add(part);
        }
        // Region-only records must never look like a city and country pair.
        boolean hasCity=!parts.isEmpty()&&parts.get(0).equals(city.strip().replaceAll("\\s+"," "));
        return String.join(hasCity?", ":" · ",parts);
    }
    String hamdb(String call,JSONObject row){
        if(!call.equalsIgnoreCase(row.optString("call")))return "";
        place=place(row.optString("addr2"),row.optString("state"),row.optString("country"));
        return valid(row.optString("grid"));
    }
    static String enc(String x){return URLEncoder.encode(x,UTF_8);}
    static String request(String url,String form,String bearer)throws Exception{
        var c=(HttpsURLConnection)URI.create(url).toURL().openConnection();
        try{
            c.setConnectTimeout(3500);c.setReadTimeout(5000);c.setInstanceFollowRedirects(false);c.setUseCaches(false);
            c.setRequestProperty("User-Agent","Conduit-Windows/1.0");
            if(bearer!=null)c.setRequestProperty("Authorization","Bearer "+bearer);
            if(form!=null){
                c.setRequestMethod("POST");c.setDoOutput(true);
                c.setRequestProperty("Content-Type","application/x-www-form-urlencoded");
                byte[] data=form.getBytes(UTF_8);
                try(var out=c.getOutputStream()){out.write(data);}finally{Arrays.fill(data,(byte)0);}
            }
            if(c.getResponseCode()!=200)throw new IOException("Directory unavailable");
            try(var in=c.getInputStream()){
                byte[] bytes=in.readNBytes(524289);
                if(bytes.length>524288)throw new IOException("Oversized directory reply");
                return new String(bytes,UTF_8);
            }
        }finally{c.disconnect();}
    }
    static String valid(String raw){
        String grid=raw.strip().toUpperCase(Locale.ROOT);
        return Bearing.valid(grid)?grid:"";
    }
    static final Pattern TAG=Pattern.compile("(?i)<([a-z0-9_]+)(?::(\\d{1,6})(?::[a-z])?)?>");
    static String logGrid(String response,String call){
        return new GridServices().logRecord(response,call);
    }
    String logRecord(String response,String call){
        int start=response.indexOf("&ADIF=");
        if(start<0||!Arrays.asList(response.substring(0,start).split("&")).contains("RESULT=OK"))return "";
        // FETCH returns HTML-escaped ADIF. Its entity ampersands are not field boundaries.
        String adif=response.substring(start+6);
        if(adif.stripLeading().toLowerCase(Locale.ROOT).startsWith("%3c"))adif=URLDecoder.decode(adif,UTF_8);
        adif=adif.replace("&lt;","<").replace("&gt;",">").replace("&quot;","\"").replace("&#039;","'").replace("&amp;","&");
        String peer="",grid="",date="",best="",latest="";
        String city="",region="",country="";
        var m=TAG.matcher(adif);
        for(int i=0;m.find(i);){
            i=m.end();String tag=m.group(1).toUpperCase(Locale.ROOT);
            if(tag.equals("EOR")||tag.equals("EOH")){
                if(tag.equals("EOR")&&peer.equalsIgnoreCase(call)&&!grid.isEmpty()&&date.compareTo(latest)>=0){
                    best=grid;latest=date;
                    place=place(city,region,country);
                }
                peer=grid=date=city=region=country="";continue;
            }
            if(m.group(2)==null)continue;
            int end=i+Integer.parseInt(m.group(2));if(end>adif.length())break;
            String value=adif.substring(i,end);i=end;
            switch(tag){case "CALL"->peer=value;case "GRIDSQUARE"->grid=valid(value);case "QSO_DATE"->date=value;
                case "QTH"->city=value;case "STATE"->region=value;case "COUNTRY"->country=value;}
        }
        return best;
    }
    static String xmlField(org.w3c.dom.Document doc,String key){
        var node=doc.getElementsByTagName(key).item(0);
        return node==null?"":node.getTextContent().strip();
    }
    org.w3c.dom.Document xml(String form)throws Exception{
        var factory=DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD,"");
        factory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(transport.request(XML,form,null).getBytes(UTF_8)));
    }
    String login(JSONObject account)throws Exception{
        return xmlField(xml("username="+enc(account.getString("user"))+"&password="+enc(account.getString("pass"))+"&agent=Conduit-Windows"),"Key");
    }
    String testXml(JSONObject account,String call)throws Exception{
        String key=login(account);
        if(key.isEmpty())return "Login failed. Check your QRZ username and password.";
        var reply=xml("s="+enc(key)+"&callsign="+enc(call));
        if(!call.equalsIgnoreCase(xmlField(reply,"call")))return "Signed in. Check your call sign and XML subscription.";
        String grid=valid(xmlField(reply,"grid"));
        if(grid.isEmpty())return "Signed in. No grid returned. Check QRZ XML access.";
        return "Verified · "+call+" · "+grid+" · Press OK to save";
    }
    String directory(String mine,String call,BooleanSupplier active)throws Exception{
        String slot="qrzxml."+mine;
        if(!Vault.has(slot))return "";
        String revision=Vault.keys.get(slot,"");
        if(!owner.equals(revision)){owner=revision;session="";loginRetry=0;}
        for(int attempt=0;attempt<2&&active.getAsBoolean();attempt++){
            if(session.isEmpty()){
                if(System.nanoTime()-loginRetry<0&&loginRetry!=0)return "";
                loginRetry=System.nanoTime()+300_000_000_000L;
                session=login(new JSONObject(Vault.get(slot)));
                if(session.isEmpty()||!active.getAsBoolean())return "";
                loginRetry=0;
            }
            var response=xml("s="+enc(session)+"&callsign="+enc(call));
            session=xmlField(response,"Key");
            if(call.equalsIgnoreCase(xmlField(response,"call"))){
                String region=xmlField(response,"state");
                place=place(xmlField(response,"addr2"),region.isEmpty()?xmlField(response,"prov"):region,xmlField(response,"country"));
                return valid(xmlField(response,"grid"));
            }
            if(!session.isEmpty())break;
        }
        return "";
    }
    String resolve(String mine,String call,GridLookup.Source primary,BooleanSupplier active){
        return resolve(mine,call,primary,active,true);
    }
    String resolve(String mine,String call,GridLookup.Source primary,BooleanSupplier active,boolean fallbackAllowed){
        place="";fromLog=false;
        if(!GridLookup.eligible(mine,call))return "";
        List<GridLookup.Source> sources=List.of(primary,
            peer->Vault.has("qrz."+mine)?logRecord(transport.request(BOOK,"KEY="+enc(Vault.get("qrz."+mine))+
                "&ACTION=FETCH&OPTION="+enc("CALL:"+peer+",MAX:25"),null),peer):"",
            peer->directory(mine,peer,active),
            peer->{
                if(!Vault.has("hamqth."+mine))return "";
                var o=new JSONObject(transport.request(HQ+peer+"?app=Conduit",null,Vault.get("hamqth."+mine)));
                if(!peer.equalsIgnoreCase(o.optString("callsign")))return "";
                var region=o.optJSONObject("region");var address=o.optJSONObject("address");
                String city=address==null?"":address.optString("city");
                place=place(city.isBlank()?o.optString("qth"):city,region==null?"":region.optString("usState"),o.optString("country"));
                return o.getJSONObject("location").optString("grid");
            });
        String fallback="";
        for(var service:sources){
            if(service!=primary&&!fallbackAllowed)break;
            place="";
            if(!active.getAsBoolean())return "";
            try{String grid=valid(service.fetch(call));if(!grid.isEmpty()){fromLog=service==sources.get(1);return grid;}}catch(Exception unavailable){}
            if(fallback.isEmpty()&&place.contains(", "))fallback=place;
        }
        place=fallback;
        return "";
    }
    String matchingPlace(String mine,String call,String grid,BooleanSupplier active){
        if(!active.getAsBoolean())return "";
        place="";
        try{
            String other=directory(mine,call,active);
            if(!other.isEmpty()&&(other.startsWith(grid)||grid.startsWith(other)))return place;
        }catch(Exception ignored){}
        return "";
    }
    static void configure(Conduit ui){
        String mine=Contacts.upper(ui.station.call);
        if(!Contact.valid(mine)){ui.error(new IOException("Enter your station call sign first."));return;}
        String xml="qrzxml."+mine,hq="hamqth."+mine;
        var user=new JTextField(mine,20);var pass=new JPasswordField(22);var token=new JPasswordField(22);
        JCheckBox forgetXml=new JCheckBox("Remove saved QRZ XML login"),forgetHq=new JCheckBox("Remove saved HamQTH key");
        var tabs=new JTabbedPane();
        var qrz=new JPanel(new java.awt.GridLayout(0,1,0,4));
        var ham=new JPanel(new java.awt.GridLayout(0,1,0,4));
        var result=new JLabel("Tests your own call sign without logging a contact.");
        var test=new JButton("Test QRZ XML");
        test.addActionListener(e->{
            String password=new String(pass.getPassword()),name=user.getText().strip();
            if(forgetXml.isSelected()||name.isBlank()||password.isEmpty()&&!Vault.has(xml)){
                result.setText("Enter your QRZ username and password first.");return;
            }
            test.setEnabled(false);result.setText("Checking QRZ XML…");
            Thread.ofVirtual().start(()->{
                String message;
                try{
                    var account=password.isEmpty()?new JSONObject(Vault.get(xml)):new JSONObject().put("user",name).put("pass",password);
                    message=new GridServices().testXml(account,mine);
                }catch(Exception ex){message="Could not reach QRZ XML. Check access and retry.";}
                String text=message;
                SwingUtilities.invokeLater(()->{
                    test.setEnabled(true);
                    if(test.isShowing()&&name.equals(user.getText().strip())&&password.equals(new String(pass.getPassword())))result.setText(text);
                });
            });
        });
        Conduit.watch(user,()->result.setText("Test again after changing the login."));
        Conduit.watch(pass,()->result.setText("Test QRZ XML before saving."));
        for(var panel:List.of(qrz,ham))panel.setBorder(BorderFactory.createEmptyBorder(10,12,10,12));
        qrz.add(new JLabel(Vault.has("qrz."+mine)?"QRZ Logbook · Key saved for past contacts":"QRZ Logbook · Add your key in Logbooks"));
        qrz.add(new JLabel("QRZ XML · QRZ.com username"));qrz.add(user);
        qrz.add(new JLabel(Vault.has(xml)?"Password saved · Leave blank to keep":"QRZ.com password"));qrz.add(pass);
        qrz.add(test);qrz.add(result);if(Vault.has(xml))qrz.add(forgetXml);
        ham.add(new JLabel("HamQTH.com · Apps and API keys"));ham.add(token);
        if(Vault.has(hq))ham.add(forgetHq);
        ham.add(new JLabel("Data provided by HamQTH.com · Register at hamqth.com"));
        tabs.addTab("QRZ",qrz);tabs.addTab("HamQTH",ham);
        Object[] fields={"Saved grids → HamDB → QRZ → HamQTH",tabs,
            "Only missing call signs go to the next service.","New login details stay on this PC."};
        try{
            if(JOptionPane.showConfirmDialog(ui,fields,"Grid lookup services · "+mine,JOptionPane.OK_CANCEL_OPTION,JOptionPane.PLAIN_MESSAGE)!=0)return;
            String password=new String(pass.getPassword()),key=new String(token.getPassword()).strip();
            String account=(!password.isEmpty()?new JSONObject().put("user",user.getText().strip()).put("pass",password).toString():"");
            if(!key.isEmpty()&&!key.matches("hqk_[a-fA-F0-9]{64}"))throw new IOException("Enter a HamQTH API key beginning with hqk_ and 64 hex digits.");
            if(!account.isEmpty()&&(user.getText().isBlank()||account.length()>1200))throw new IOException("Check your QRZ username and password.");
            if(forgetXml.isSelected())Vault.forget(xml);else if(!account.isEmpty())Vault.save(xml,account);
            if(forgetHq.isSelected())Vault.forget(hq);else if(!key.isEmpty())Vault.save(hq,key);
            ui.desk.face.grids.reset();ui.status("Grid lookup settings saved");
        }catch(IOException e){ui.error(e);}finally{pass.setText("");token.setText("");}
    }
}
