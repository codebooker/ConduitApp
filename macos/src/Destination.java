package local.relay.voice;
import java.util.Locale;

final class Destination {
    static final String OWN_ID="That’s your DMR ID. Choose another contact.";
    static final class OwnId extends IllegalArgumentException {
        OwnId(){super(OWN_ID);}
    }
    static boolean self(int target,int id){return direct(target)&&number(target)==id;}
    // First idle millisecond at which a BrandMeister stream expires.
    static final int BM_IDLE_MS=1301;
    // REF and XRF share the same decoder and network handoff deadline.
    static final int DSTAR_IDLE_MS=1200;
    // P25 can resume the same caller after a brief decoder pause.
    static final int P25_CALLER_MS=1400;
    static final int PRIVATE=1<<24;
    static boolean direct(int n){return n>=PRIVATE&&n<TGIF;}
    static final int TGIF=PRIVATE*2;
    // Stable high-byte tags keep existing favorites and log keys intact.
    enum Network {
        BM(0,"BrandMeister","bm","",0),
        TGIF_NET(2,"TGIF","tgif","tgif.network",3),
        FREE(3,"FreeDMR","freedmr","usasoutheast.net",5),
        SYSTEM_X(4,"System X","systemx","dmr.freestar.network",6),
        ADN(5,"ADN","adn","",7);
        final int tag,kind;
        final String label,key,defaultHost;
        Network(int tag,String label,String key,String host,int kind){
            this.tag=tag*PRIVATE;this.label=label;this.key=key;defaultHost=host;this.kind=kind;
        }
        int group(int number){
            if(number<1||number>=PRIVATE)throw new IllegalArgumentException("Check talkgroup");
            return tag+number;
        }
        boolean custom(){return this!=BM&&this!=TGIF_NET;}
        static Network forKind(int k){
            for(Network network:values())if(network.kind==k)return network;
            throw new IllegalArgumentException("Unknown DMR network");
        }
    }
    static Network network(int n){
        switch(n>>>24){
            case 2:return Network.TGIF_NET;
            case 3:return Network.FREE;
            case 4:return Network.SYSTEM_X;
            case 5:return Network.ADN;
            default:return Network.BM;
        }
    }
    static boolean homebrew(int n){return n>TGIF&&n<6*PRIVATE&&number(n)!=0;}
    static boolean tgif(int n){return n>TGIF&&n<TGIF+PRIVATE;}
    static boolean reconnect(int from,int to){return from<0||to<0||network(from)!=network(to);}
    static int number(int n){return n&(PRIVATE-1);}
    static boolean valid(int n){
        return homebrew(n)||n>0&&(n<PRIVATE||n>=PRIVATE+1000000&&n<=PRIVATE+9999999);
    }
    // Keep existing -nnnmm REF identifiers unchanged. XRF occupies the next block.
    static boolean xrf(int n){return n<=-100000&&n>=-199926;}
    // A separate stable range for every three-character base-36 designator and module.
    private static final int M17_BASE=1000000;
    // Outside the ordinary module range. Preserve test addressing across
    // service recovery, quick tune and station history.
    static final int M17_ECHO=-5900001;
    static boolean m17(int n){return n==M17_ECHO||n<=-M17_BASE&&n>=-(M17_BASE+46655*100+26)&&module(n)>='A'&&module(n)<='Z';}
    static boolean m17(String target){return target.startsWith("M17-");}
    private static final int YSF_BASE=6000000;
    static boolean ysf(int n){return n<=-YSF_BASE&&n>-(YSF_BASE+100000);}
    static boolean ysf(String s){return s.startsWith("YSF ");}
    static String ysfId(int n){
        if(!ysf(n))throw new IllegalArgumentException("Check YSF reflector");
        return String.format(Locale.ROOT,"%05d",-n-YSF_BASE);
    }
    static int ysfCode(String text){
        String id=text.trim().toUpperCase(Locale.ROOT).replaceFirst("^YSF *","");
        if(!id.matches("[0-9]{1,5}"))throw new IllegalArgumentException("Use a YSF reflector number");
        return -YSF_BASE-Integer.parseInt(id);
    }
    private static final int NXDN_BASE=8000000;
    static boolean nxdn(int n){return n< -NXDN_BASE&&n>=-(NXDN_BASE+65535);}
    static boolean nxdn(String target){return target.startsWith("NXDN ");}
    static int nxdnId(int n){
        if(!nxdn(n))throw new IllegalArgumentException("Check NXDN talkgroup");
        return -n-NXDN_BASE;
    }
    static int nxdnCode(String input){
        String text=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^NXDN *","").replaceFirst("^TG *","");
        if(!text.matches("[1-9][0-9]{0,4}")||Integer.parseInt(text)>65535)throw new IllegalArgumentException("Use NXDN 65000");
        return -NXDN_BASE-Integer.parseInt(text);
    }
    private static final int P25_BASE=7000000;
    static boolean p25(int n){return n< -P25_BASE&&n>=-(P25_BASE+65535);}
    static boolean p25(String target){return target.startsWith("P25 ");}
    static int p25Id(int n){
        if(!p25(n))throw new IllegalArgumentException("Check P25 talkgroup");
        return -n-P25_BASE;
    }
    static int p25Code(String input){
        String text=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^P25 *","").replaceFirst("^TG *","");
        if(!text.matches("[1-9][0-9]{0,4}")||Integer.parseInt(text)>65535)throw new IllegalArgumentException("Use P25 12345");
        return -P25_BASE-Integer.parseInt(text);
    }
    static boolean echoLink(int n){return n< -40000000&&n>=-1039999999;}
    static boolean echoLink(String target){return target.startsWith("EL ");}
    static int echoCode(String input){
        String n=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^(ECHOLINK|EL) *","");
        if(!n.matches("[1-9][0-9]{0,8}"))throw new IllegalArgumentException("Enter an EchoLink node number");
        return -40000000-Integer.parseInt(n);
    }
    static boolean node(int n){return n<=-30001000&&n>=-39999999;}
    static boolean node(String target){return target.startsWith("NODE ");}
    static int nodeCode(String input){
        String n=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^NODE *","");
        if(!n.matches("[1-9][0-9]{3,6}"))throw new IllegalArgumentException("Use a 4 to 7 digit node number");
        return -30000000-Integer.parseInt(n);
    }
    static boolean asl(int n){return n<=-20001000&&n>=-29999999;}
    static boolean asl(String s){return s.startsWith("ASL ");}
    static int aslCode(String input){
        String n=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^(ASL|ALLSTARLINK|ALLSTAR|WT) *","");
        if(!n.matches("[1-9][0-9]{3,6}"))throw new IllegalArgumentException("Use a 4 to 7 digit AllStarLink node");
        return -20000000-Integer.parseInt(n);
    }
    static boolean iax(int n){return n< -10000000&&n>=-19999999;}
    static boolean iax(String target){return target.startsWith("IAX ");}
    static int iaxCode(String input){
        String value=input.trim().toUpperCase(Locale.ROOT).replaceFirst("^IAX +","");
        if(!value.matches("[1-9][0-9]{0,6}"))throw new IllegalArgumentException("Use a numeric IAX node");
        return -10000000-Integer.parseInt(value);
    }
    static String mode(String target){return echoLink(target)?"EchoLink":node(target)?"AllStarLink":asl(target)?"AllStarLink":iax(target)?"IAX":nxdn(target)?"NXDN":p25(target)?"P25":ysf(target)?"C4FM":m17(target)?"M17":star(target)?"DSTAR":"DMR";}
    static String displayMode(String target){return star(target)?"D-STAR":mode(target);}
    static int m17Code(String text){
        String s=text.trim().toUpperCase(Locale.ROOT).replace(" ","");
        if(s.equals("M17-M17A#PARROT"))return M17_ECHO;
        if(!s.matches("M17-[A-Z0-9]{3}[A-Z]"))throw new IllegalArgumentException("Use M17-M17 C");
        return -(M17_BASE+Integer.parseInt(s.substring(4,7),36)*100+s.charAt(7)-64);
    }
    static boolean favorite(int n){
        if(n>=0)return valid(n);
        if(echoLink(n)||node(n)||asl(n)||iax(n)||nxdn(n)||p25(n)||ysf(n)||m17(n))return true;
        return dstar(n);
    }
    static boolean dstar(int n){
        if(n>=0||n< -199926)return false;
        int module=(-n)%100;
        return refNumber(n)>0&&module>=1&&module<=26;
    }
    static int refNumber(int n){return (-n/100)%1000;}
    static boolean star(String target){return target.startsWith("REF")||target.startsWith("XRF");}
    static String host(int n){return xrf(n)?"XRF":ref(n).toLowerCase(Locale.ROOT)+".dstargateway.org";}
    static int port(int n){return xrf(n)?DExtra.PORT:20001;}
    static int reflector(String s){
        s=s.toUpperCase(Locale.ROOT).replace(" ","");
        if(!s.matches("(REF|XRF)[0-9]{3}[A-Z]")||s.substring(3,6).equals("000"))throw new IllegalArgumentException();
        int family=s.startsWith("XRF")?100000:0;
        return -(family+Integer.parseInt(s.substring(3,6))*100+s.charAt(6)-64);
    }
    static String ref(int n){
        if(n==M17_ECHO)return "M17-M17";
        if(m17(n)){
            String digits="00"+Integer.toString((-n-M17_BASE)/100,36).toUpperCase(Locale.ROOT);
            return "M17-"+digits.substring(digits.length()-3);
        }
        return String.format(Locale.US,xrf(n)?"XRF%03d":"REF%03d",refNumber(n));}
    static char module(int n){return (char)(64+(-n)%100);}
    static String target(int n){
        if(n==M17_ECHO)return "M17-M17 A #PARROT";
        return echoLink(n)?"EL "+(-n-40000000):node(n)?"NODE "+(-n-30000000):asl(n)?"ASL "+(-n-20000000):iax(n)?"IAX "+(-n-10000000):nxdn(n)?"NXDN "+nxdnId(n):p25(n)?"P25 "+p25Id(n):ysf(n)?"YSF "+ysfId(n):n<0?ref(n)+" "+module(n):homebrew(n)?network(n).label+" "+number(n):direct(n)?"Direct "+number(n):"TG "+n;
    }
}
