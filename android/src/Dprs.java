package local.relay.voice;
import java.util.regex.*;

/** Decode only uncompressed position reports from the current speaker. No persistence. */
final class Dprs {
    private static final Pattern POS=Pattern.compile(
        "([A-Z0-9]{3,7})(?:-[A-Z0-9]{1,2})?>[A-Z0-9,*-]{1,65}:(?:[!=]|[/@][0-9]{6}[zh/])"+
        "([0-9]{2})([0-5][0-9])\\.([0-9]{2})([NS])[A-Za-z0-9/\\\\]"+
        "([0-9]{3})([0-5][0-9])\\.([0-9]{2})([EW])[!-~]");
    private final byte[] block=new byte[6];
    private final StringBuilder data=new StringBuilder(160);
    private int previous=-1;
    private boolean delivered;
    void reset(){previous=-1;delivered=false;data.setLength(0);}
    String accept(String station,int seq,byte[] frame){
        if(delivered)return null;
        if(seq!=(previous+1)%21)data.setLength(0);
        boolean paired=previous==seq-1;
        previous=seq;
        if(seq==0)return null;
        int offset=seq%2==1?0:3;
        block[offset]=(byte)(frame[26]^0x70);
        block[offset+1]=(byte)(frame[27]^0x4f);
        block[offset+2]=(byte)(frame[28]^0x93);
        if(offset==0||!paired)return null;
        int length=(block[0]&255)-0x30;
        if(length<1||length>5)return null;
        for(int i=1;i<=length;i++){
            int c=block[i]&255;
            if(c==13){
                String grid=parse(data.toString(),station);
                data.setLength(0);
                if(grid!=null){delivered=true;return grid;}
            }else if(c<32||c>126||data.length()>=256)data.setLength(0);
            else if(data.length()!=0||c=='$')data.append((char)c);
        }
        return null;
    }
    static String parse(String line,String station){
        if(!line.startsWith("$$CRC")||line.length()<11||line.length()>256||line.charAt(9)!=',')return null;
        int expected=0;
        for(int i=5;i<9;i++){
            int digit=Character.digit(line.charAt(i),16);
            if(digit<0)return null;
            expected=expected*16+digit;
        }
        int crc=0xffff;
        for(int i=10;i<=line.length();i++){
            crc^=i==line.length()?13:line.charAt(i);
            for(int j=0;j<8;j++)crc=(crc>>>1)^((crc&1)!=0?0x8408:0);
        }
        if((crc^0xffff)!=expected)return null;
        Matcher p=POS.matcher(line.substring(10));
        if(!p.lookingAt()||!p.group(1).equals(station))return null;
        // Integer hundredths of a minute avoid rounding into adjacent grids.
        int y=coordinate(p,2),x=coordinate(p,6);
        if(y>=540000||x>=1080000)return null;
        if(p.group(5).equals("S"))y=-y;
        if(p.group(9).equals("W"))x=-x;
        y+=540000;x+=1080000;
        return new String(new char[]{(char)('A'+x/120000),(char)('A'+y/60000),
            (char)('0'+x/12000%10),(char)('0'+y/6000%10),
            (char)('A'+x/500%24),(char)('A'+y/250%24)});
    }
    private static int coordinate(Matcher p,int i){
        return Integer.parseInt(p.group(i))*6000+Integer.parseInt(p.group(i+1))*100+Integer.parseInt(p.group(i+2));
    }
}
