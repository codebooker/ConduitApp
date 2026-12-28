package local.relay.voice;

import java.util.*;
import static local.relay.voice.AudioTests.Version.*;

public class AudioTestsTest {
    public static void main(String[] args){
        System.loadLibrary("relay");
        short[] phrase=new short[16003];
        for(int i=0;i<phrase.length;i++)phrase[i]=(short)(4000*Math.sin(.1*i)+1800*Math.sin(.24*i));
        var original=phrase.clone();
        for(var v:AudioTests.Version.values()){
            var ref=v.mode==null?BM:v;
            short[] output=AudioTests.render(phrase,v,ref,-12,false,()->true);
            assert Arrays.equals(original,phrase);
            assert AudioTests.render(phrase,v,ref,-12,false,()->false)==null;
            if(v==ORIGINAL){assert output==phrase;continue;}
            assert output.length>=phrase.length/2&&output.length<=phrase.length/2+1900:v+" "+output.length;
            int peak=0;for(short x:output)peak=Math.max(peak,Math.abs((int)x));
            assert peak>0:v;
            if(v!=FILTERED)assert !Arrays.equals(output,AudioTests.render(phrase,FILTERED,v,-12,false,()->true)):v;
            if(v.m17())assert !Arrays.equals(output,AudioTests.render(phrase,v,v,-12,true,()->true));
        }
        System.out.println("PASS 12 offline listening choices, cancellation, original preservation and lighter M17");
    }
}
