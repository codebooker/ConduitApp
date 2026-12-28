package local.relay.voice;

import java.nio.*;
import java.nio.file.*;
import java.util.Arrays;
import java.util.HexFormat;
import java.security.MessageDigest;

/** Compare an M17Replies binary export against the Windows playback path.
 * Supply the export as the sole argument. The mobile generator runs separately.
 */
final class WindowsM17Rows {
    private static short[] read(ByteBuffer data){
        short[] pcm=new short[320];
        for(int i=0;i<pcm.length;i++)pcm[i]=data.getShort();
        return pcm;
    }
    private static String digest(byte[] bytes)throws Exception{
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
    private static double onset(short[] samples){
        double sum=0;
        for(int i=0;i<160;i++)sum+=(double)samples[i]*samples[i];
        return Math.sqrt(sum);
    }
    static void compare(Path file)throws Exception{
        var data=ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        // Keep the original archives intact. Only the six mixed replies
        // re-rendered independently with Android Playback may change.
        String corrected=switch(digest(data.array())){
            case "1f262efdacdf6da437273fcc5bc60cda413cd387147e9e7ab12ff8aced214258" ->
                "9dd847a01d6e2e43a1b2ef41d5c0e47533b8c26fef9683b4b840c5425f18d98c";
            case "2cc2484395d607650d6b992529d8348ad5e6bbd774170a239cb446b0dfca0dc8" ->
                "eeb95c5f1a93fc2dbfa255d61e9d55b9f26684f420c644b6578f9f9218ed124f";
            default -> null;
        };
        if(data.remaining()%2563!=0)throw new IllegalArgumentException("Incomplete M17 reply row");
        int rows=0,quiet=0,loud=0;
        int[] counts=new int[4];
        while(data.hasRemaining()){
            int width=data.get()&255,mask=data.get()&255,preset=data.get()&255;
            if((width!=8&&width!=16)||mask>15||preset>1)throw new IllegalArgumentException("Invalid row "+rows);
            boolean high=width==16;
            counts[(high?2:0)+preset]++;
            var prior=read(data);
            var reply=read(data);
            var expected=read(data);
            var expectedReturn=read(data);
            var level=ReceiveLevel.forCodec2(preset==1,high);
            var meter=new RadioSignal();
            var tail=new Session.VoiceTail();
            byte[] flags=new byte[width];
            for(int i=0;i<5;i++)tail.process(meter,level,prior,true,false,flags);
            tail.process(meter,level,new short[320],true,true,null);
            // The export carries decoded PCM. Restore only the four voice bits.
            flags[0]=(byte)((mask&3)<<6);
            if(high)flags[8]=(byte)((mask>>>2)<<6);
            else flags[1]=(byte)(mask>>>2);
            var actual=tail.process(meter,level,reply,true,false,flags);
            if(corrected!=null&&mask==13&&!Arrays.equals(actual,expected)){
                if(!high)Codec2.softenPeaks(reply);
                for(int i=0;i<24;i++)reply[i]=(short)(reply[i]*i/24);
                double before=onset(expected)/onset(reply),after=onset(actual)/onset(reply);
                if(!(before<.25&&after>=.4&&after<=1))throw new AssertionError("Mixed onset "+rows);
                System.out.printf("M17 row %d onset %.3f to %.3f%n",rows,before,after);
                int offset=data.position()-1280;
                for(short sample:actual){
                    if(Math.abs((int)sample)>7095)throw new AssertionError("Crest "+rows);
                    data.putShort(offset,sample);
                    offset+=2;
                }
            }else if(!Arrays.equals(actual,expected)){
                if(quiet++<3)System.out.println("Quiet mismatch row "+rows+" sample "+Arrays.mismatch(actual,expected));
            }
            short[] back=new short[320];
            for(int i=0;i<320;i++)back[i]=(short)Math.round(26000*Math.sin(i*Math.PI/10));
            var returned=tail.process(meter,level,back,true,false,new byte[width]);
            if(!Arrays.equals(returned,expectedReturn)){
                if(loud++<3)System.out.println("Return mismatch row "+rows+" sample "+Arrays.mismatch(returned,expectedReturn));
            }
            rows++;
        }
        for(int count:counts)if(count==0)throw new AssertionError("Missing codec or preset");
        if(corrected!=null&&!digest(data.array()).equals(corrected))throw new AssertionError("Android playback mismatch");
        if(quiet+loud!=0)throw new AssertionError(rows+" rows, mismatches "+quiet+" quiet and "+loud+" loud");
        System.out.println("PASS "+rows+" M17 replies and loud returns, exact samples "+Arrays.toString(counts));
    }
    // M17Replies second export contains post-decoder PCM including the join fade.
    // Applying the speaker join or 1600 peak softening again would change it.
    static void vowels(Path file)throws Exception{
        var data=ByteBuffer.wrap(Files.readAllBytes(file)).order(ByteOrder.LITTLE_ENDIAN);
        int rows=0;
        int[] mismatches=new int[4];
        double normal1600Delta=0;
        double worst=0;
        int worstRow=-1;
        int[] counts=new int[4];
        while(data.hasRemaining()){
            int width=data.get()&255,mask=data.get()&255,preset=data.get()&255;
            if((width!=8&&width!=16)||mask!=15||preset>1)throw new AssertionError("Bad row "+rows);
            counts[(width==16?2:0)+preset]++;
            short[] soft=read(data),gap=read(data),returned=read(data),expected=read(data);
            var level=ReceiveLevel.forCodec2(preset==1,width==16);
            var control=ReceiveLevel.forCodec2(preset==1,width==16);
            for(int i=0;i<5;i++){level.apply(soft,mask);control.apply(soft,mask);}
            level.concealed(gap);
            short[] actual=level.apply(returned,mask);
            if(!Arrays.equals(expected,actual))mismatches[(width==16?2:0)+preset]++;
            // Windows normal 1600 uses a faster post-attack release to keep
            // cross-mode spread below 3 dB. Compare its energy separately.
            if(width==8&&preset==0)normal1600Delta=Math.max(normal1600Delta,deviation(actual,expected));
            double db=deviation(actual,control.apply(returned,mask));
            if(db>worst){worst=db;worstRow=rows;}
            rows++;
        }
        for(int count:counts)if(count==0)throw new AssertionError("Missing codec or preset");
        String result=rows+" M17 vowels, "+Arrays.toString(mismatches)+" nonidentical rows by preset, worst "+worst+" dB at row "+worstRow;
        result+=", normal 1600 vs Android "+normal1600Delta+" dB";
        if(mismatches[1]+mismatches[2]+mismatches[3]!=0||normal1600Delta>=1||worst>=1)throw new AssertionError(result);
        System.out.println("PASS "+result);
    }
    static double deviation(short[] actual,short[] reference){
        double a=0,b=0;
        for(int i=0;i<actual.length;i++){
            a+=(double)actual[i]*actual[i];b+=(double)reference[i]*reference[i];
        }
        return a>0&&b>0?Math.abs(10*Math.log10(a/b)):Double.POSITIVE_INFINITY;
    }
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        if(args[0].equals("--vowels"))vowels(Path.of(args[1]));
        else compare(Path.of(args[0]));
    }
}
