package local.relay.voice;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class FavoriteSpeech {
    private static final String[] NATO=("Alpha Bravo Charlie Delta Echo Foxtrot Golf Hotel India Juliett Kilo Lima Mike November Oscar Papa Quebec Romeo Sierra Tango Uniform Victor Whiskey Xray Yankee Zulu").split(" ");
    private static String spell(String s){return s.replace("", " ").trim();}

    static String phrase(int n,String name){
        if(n==0)return "Group change failed";
        if(n>0){
            if(Destination.direct(n))return "D M R, Direct, "+name;
            String network=Destination.tgif(n)?"T G I F, ":Destination.homebrew(n)?Destination.network(n).label+", ":"";
            String number=Destination.number(n)==3100?"thirty one hundred":Integer.toString(Destination.number(n));
            return "D M R, "+network+number+", "+("USA".equals(name)?"U S A":name);
        }
        if(Destination.echoLink(n))return "Echo Link, "+spell(Destination.target(n).substring(3));
        if(Destination.node(n))return "Node mode, "+spell(Destination.target(n).substring(5));
        if(Destination.asl(n))return "All Star, "+spell(Destination.target(n).substring(4));
        if(Destination.iax(n))return "I A X, "+spell(Destination.target(n).substring(4));
        if(Destination.nxdn(n))return "N X D N, "+spell(String.valueOf(Destination.nxdnId(n)));
        if(Destination.p25(n))return "P twenty five, "+spell(String.valueOf(Destination.p25Id(n)));
        if(Destination.ysf(n))return "Y S F, "+spell(Destination.ysfId(n));
        if(n==Destination.M17_ECHO)return "M seventeen, Parrot";
        String module=NATO[Destination.module(n)-65];
        if(Destination.m17(n))return "M seventeen, "+spell(Destination.ref(n).substring(4))+", "+module;
        return (Destination.xrf(n)?"X R F, ":"D Star reflector ")+Destination.refNumber(n)+" "+module;
    }

    // TTS engines may return different sample rates and optional RIFF chunks.
    // Preserve the existing 16 kHz mono handset path and prompt gain.
    static short[] samples(byte[] wav){
        ByteBuffer b=ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN);
        if(wav.length<44||b.getInt(0)!=0x46464952||b.getInt(8)!=0x45564157)return null;
        int hz=0,channels=0;
        for(int pos=12;pos<=wav.length-8;){
            int tag=b.getInt(pos),size=b.getInt(pos+4);
            pos+=8;
            if(size<0||size>wav.length-pos)return null;
            if(tag==0x20746d66){
                if(size<16||b.getShort(pos)!=1||b.getShort(pos+14)!=16)return null;
                channels=b.getShort(pos+2);hz=b.getInt(pos+4);
                if((channels!=1&&channels!=2)||hz<8000||hz>48000)return null;
            }else if(tag==0x61746164){
                if(hz==0||size<200||size%(2*channels)!=0)return null;
                int frames=size/(2*channels);
                if(frames>hz*15)return null;
                short[] out=new short[(int)(frames*16000L/hz)];
                for(int i=0;i<out.length;i++){
                    int offset=pos+2*channels*(int)(i*(long)hz/16000);
                    int value=b.getShort(offset);
                    if(channels==2)value=(value+b.getShort(offset+2))/2;
                    out[i]=(short)(value*.48);
                }
                return out;
            }
            pos+=size+(size&1);
        }
        return null;
    }
    static short[] cue(boolean failed){
        short[] s=new short[failed?3200:1280];
        for(int i=0;i<s.length;i++){
            int hz=failed?(i<s.length/2?520:340):670;
            s[i]=(short)(2200*Math.sin(Math.PI*i/s.length)*Math.sin(2*Math.PI*hz*i/16000));
        }
        return s;
    }
}
