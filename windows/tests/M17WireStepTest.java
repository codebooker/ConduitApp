package local.relay.voice;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;

// Synthetic Codec2StepTest (Android 271af9a4), Windows encoder ce2fe94b.
// Run each preset in a fresh JVM to keep the native decoder order identical.
public final class M17WireStepTest {
    static void measure(List<String> lines,boolean high,boolean lighter,boolean mac){
        CRC32 wire=new CRC32(),raw=new CRC32();
        double[] power=new double[2];
        int peak=0;
        var level=ReceiveLevel.forCodec2(lighter,high);
        try(var rx=new Codec2(high,false,lighter)){
            for(int i=0;i<60;i++){
                byte[] bits=HexFormat.of().parseHex(lines.get((high?0:60)+i));
                wire.update(bits);
                short[] pcm=rx.decodeRaw(bits);
                for(short sample:pcm){raw.update(sample);raw.update(sample>>>8);}
                if(!high)Codec2.softenPeaks(pcm);
                short[] out=level.apply(pcm,Codec2.voiceMask(bits));
                for(short sample:out)peak=Math.max(peak,Math.abs((int)sample));
                if(i%30>=10)for(short sample:out)power[i/30]+=sample*sample;
            }
        }
        long expected=mac?(high?0x5dd520c3L:0x30999f97L):(high?0x515f66ceL:0x35684aa0L);
        if(wire.getValue()!=expected)throw new AssertionError("Unexpected wire fixture");
        if(!(power[0]>0&&power[1]>0))throw new AssertionError("Silent output");
        double residual=10*Math.log10(power[0]/power[1]);
        System.out.printf(Locale.ROOT,"%d %s wire %08x raw %08x residual %.3f dB peak %d%n",
            high?3200:1600,lighter?"lighter":"normal",wire.getValue(),raw.getValue(),residual,peak);
        if(Math.abs(residual)>=2||peak>=32767)throw new AssertionError("M17 step or clipping regression");
    }
    public static void main(String[] args)throws Exception{
        boolean mac=args.length==3&&args[2].equals("--mac-wire");
        if((args.length!=2&&!mac)||!List.of("lighter","normal").contains(args[1]))
            throw new IllegalArgumentException("M17WireStepTest <m17-step.hex> lighter|normal [--mac-wire]");
        var lines=Files.readAllLines(Path.of(args[0]));
        if(lines.size()!=120)throw new AssertionError("Expected 120 packets");
        measure(lines,true,args[1].equals("lighter"),mac);
        measure(lines,false,args[1].equals("lighter"),mac);
    }
}
