package local.relay.voice;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;

// Compile with Android 271af9a4 Codec2StepTest and the host's Codec2 wrapper.
// Generate only the synthetic step. Never read recordings or use a microphone.
public final class M17WireExport {
    public static void main(String[] args)throws Exception{
        if(args.length!=1)throw new IllegalArgumentException("M17WireExport <new-file.hex>");
        var input=Codec2StepTest.input();
        var source=new CRC32();
        Codec2StepTest.update(source,input);
        if(source.getValue()!=0xabd2b0c7L)throw new AssertionError("Unexpected step input");
        var lines=new ArrayList<String>();
        for(boolean high:new boolean[]{true,false}){
            var wire=new CRC32();
            try(var tx=new Codec2(high,true);var rx=new Codec2(high,false,true)){
                for(int i=0;i<60;i++){
                    byte[] bits=tx.microphone(Arrays.copyOfRange(input,640*i,640*(i+1)));
                    wire.update(bits);
                    lines.add(HexFormat.of().formatHex(bits));
                    // Preserve the original native call order, including the decoder.
                    rx.decodeRaw(bits);
                }
            }
            System.out.printf("%d wire %08x%n",high?3200:1600,wire.getValue());
        }
        Files.write(Path.of(args[0]),lines,StandardOpenOption.CREATE_NEW);
    }
}
