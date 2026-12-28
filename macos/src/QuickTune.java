package local.relay.voice;

import java.util.Locale;
import java.util.regex.*;

/** Only supported destinations appear here. Never reinterpret an explicit choice on a parse error. */
final class QuickTune {
    private static final Pattern REF=Pattern.compile("(?:(REF|XRF) *)?([0-9]{1,3}) *([A-Z])");
    enum Mode {
        BRANDMEISTER("BrandMeister DMR","Talkgroup number, such as 31801"){
            int decode(String s){
                String number=s.replaceFirst("^(BRANDMEISTER|BM|TG) *","");
                return LoginInput.group(number)?Integer.parseInt(number):0;
            }
        },
        DSTAR("D-STAR","Reflector and module, such as REF030 C or 30C"){
            int decode(String s){
                Matcher ref=REF.matcher(s);
                if(!ref.matches())return 0;
                int number=Integer.parseInt(ref.group(2));
                if(number==0)return 0;
                return Destination.reflector(String.format(Locale.ROOT,"%s%03d%s",
                    "XRF".equals(ref.group(1))?"XRF":"REF",number,ref.group(3)));
            }
        },
        M17("M17","Reflector and module, such as M17-M17 C"){
            int decode(String s){
                try{return Destination.m17Code(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        ECHOLINK("EchoLink","Node number, such as EL 123456"){
            int decode(String s){
                try{return Destination.echoCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        NODE("AllStarLink Node","Destination node, such as NODE 12345"){
            int decode(String s){
                try{return Destination.nodeCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        ASL("AllStarLink AppAuth","Enter ASL 12345 or WT 12345 for portal access"){
            int decode(String s){
                try{return Destination.aslCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        IAX("IAX Direct","Node number from Settings → IAX Direct"){
            int decode(String s){
                try{return Destination.iaxCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        NXDN("NXDN","Reflector talkgroup from 1 to 65535"){
            int decode(String s){
                try{return Destination.nxdnCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        P25("P25","Reflector talkgroup from 1 to 65535"){
            int decode(String s){
                try{return Destination.p25Code(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        YSF("System Fusion","YSF reflector number, such as YSF 12345"){
            int decode(String s){
                try{return Destination.ysfCode(s);}
                catch(IllegalArgumentException invalid){return 0;}
            }
        },
        TGIF(Destination.Network.TGIF_NET),
        FREE(Destination.Network.FREE),
        SYSTEM_X(Destination.Network.SYSTEM_X),
        ADN(Destination.Network.ADN);
        final Destination.Network network;
        Mode(Destination.Network network){
            this.network=network;label=network.label;hint="Talkgroup number on "+label+".";
        }
        int decode(String s){
            String number=s.replaceFirst("^"+label.toUpperCase(Locale.ROOT).replace(" "," *")+" *(TG *)?","");
            return LoginInput.group(number)?network.group(Integer.parseInt(number)):0;
        }
        final String label,hint;
        Mode(String label,String hint){this.label=label;this.hint=hint;network=null;}

    }
    private static String normalize(String s){return s.trim().toUpperCase(Locale.ROOT);}
    static Mode suggest(String input){
        String s=normalize(input);
        if(s.startsWith("EL")||s.startsWith("ECHOLINK"))return Mode.ECHOLINK;
        if(s.startsWith("NODE"))return Mode.NODE;
        if(s.startsWith("ASL")||s.startsWith("WT")||s.startsWith("ALLSTAR"))return Mode.ASL;
        if(s.startsWith("IAX"))return Mode.IAX;
        if(s.startsWith("NXDN"))return Mode.NXDN;
        if(s.startsWith("P25"))return Mode.P25;
        if(s.startsWith("YSF"))return Mode.YSF;
        if(s.startsWith("M17"))return Mode.M17;
        for(Mode mode:Mode.values())if(mode.network!=null&&s.replace(" ","").startsWith(mode.network.key.toUpperCase(Locale.ROOT)))return mode;
        if(s.startsWith("REF")||s.startsWith("XRF")||REF.matcher(s).matches())return Mode.DSTAR;
        return Mode.BRANDMEISTER;
    }
    static int parse(String input){return parse(input,null);}
    static int parse(String input,Mode choice){
        return (choice==null?suggest(input):choice).decode(normalize(input));
    }
    // A plain number belongs to the current system, even if out of range there.
    // A direct BrandMeister contact supplies only its network, never its private ID.
    static Mode currentMode(int destination,String input){
        Mode current=Destination.direct(destination)&&Destination.valid(destination)?
            Mode.BRANDMEISTER:retryMode(destination);
        if(current==null)return null;
        String s=normalize(input);
        if(s.isEmpty()||s.matches("[0-9]+")||s.matches("TG *[0-9]*"))return current;
        Mode typed=suggest(s);
        if(typed==Mode.BRANDMEISTER&&!s.startsWith("BM")&&!s.startsWith("BRANDMEISTER"))return current;
        return typed;
    }
    static Mode retryMode(int n){
        if(!Destination.favorite(n)||Destination.direct(n))return null;
        if(Destination.echoLink(n))return Mode.ECHOLINK;
        if(Destination.node(n))return Mode.NODE;
        if(Destination.asl(n))return Mode.ASL;
        if(Destination.iax(n))return Mode.IAX;
        if(Destination.nxdn(n))return Mode.NXDN;
        if(Destination.p25(n))return Mode.P25;
        if(Destination.ysf(n))return Mode.YSF;
        if(n<0)return Destination.m17(n)?Mode.M17:Mode.DSTAR;
        for(Mode mode:Mode.values())if(mode.network==Destination.network(n))return mode;
        return Mode.BRANDMEISTER;
    }
    static String retryText(int n){
        if(retryMode(n)==null)return "";
        return n<0?Destination.target(n):Integer.toString(Destination.number(n));
    }
    static String preview(int n){
        if(n==0)return "Enter a talkgroup or a reflector with its module.";
        if(Destination.echoLink(n))return "EchoLink  ·  Node "+Destination.target(n).substring(3);
        if(Destination.node(n))return "Node Mode  ·  To "+Destination.target(n).substring(5);
        if(Destination.asl(n))return "AllStarLink AppAuth  ·  Node "+Destination.target(n).substring(4);
        if(Destination.iax(n))return "IAX Direct  ·  Node "+Destination.target(n).substring(4);
        if(Destination.nxdn(n))return "NXDN  ·  Talkgroup "+Destination.nxdnId(n);
        if(Destination.p25(n))return "P25  ·  Talkgroup "+Destination.p25Id(n);
        String type=Destination.ysf(n)?"System Fusion":Destination.m17(n)?"M17":n<0?"D-STAR":Destination.network(n).label;
        return type+" · "+(Destination.homebrew(n)?"TG "+Destination.number(n):Destination.target(n))+
            (Destination.xrf(n)?" · Listen only":"");
    }
}
