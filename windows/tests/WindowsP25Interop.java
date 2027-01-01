package local.relay.voice;

import java.nio.file.*;
import java.util.*;

public final class WindowsP25Interop {
    public static void main(String[] args)throws Exception{
        Path dir=Path.of(args[0]);
        for(int hz:new int[]{80,125,200,250}){
            Path input=dir.resolve("tx.words"),output=dir.resolve("rx.words");
            try(var tx=new Imbe(true);var out=Files.newOutputStream(input)){
                for(int f=0;f<100;f++){
                    short[] pcm=new short[320];
                    for(int j=0;j<320;j++){
                        double a=2*Math.PI*hz*(f*320+j)/16000.;
                        pcm[j]=(short)(8000*(Math.sin(a)+.45*Math.sin(2*a)+.25*Math.sin(3*a)));
                    }
                    out.write(tx.microphone(pcm));
                }
            }
            if(Files.size(input)!=1100||new ProcessBuilder(dir.resolve("reference.exe").toString(),
                ""+hz,input.toString(),output.toString()).inheritIO().start().waitFor()!=0)
                throw new AssertionError("TX23 to reference at "+hz);
            byte[] data=Files.readAllBytes(output);
            if(data.length!=1100)throw new AssertionError();
            short[] decoded=new short[16000];
            try(var rx=new Imbe(false)){
                for(int i=0;i<100;i++)
                    System.arraycopy(rx.decode(Arrays.copyOfRange(data,i*11,i*11+11)),0,decoded,i*160,160);
            }
            double energy=0,error=0;
            for(int i=3200;i<decoded.length;i++){
                double x=decoded[i],d=x-decoded[i-8000/hz];
                energy+=x*x;error+=d*d;
            }
            System.out.printf("Reference to Rust %d Hz, normalized periodic error %.3f%n",hz,error/energy);
            if(!(energy>1e7&&error<energy*.4))throw new AssertionError("Reference to Rust at "+hz);
        }
        try(var in=Files.newInputStream(dir.resolve("rx.words"))){
            System.setIn(in);
            P25SpeakerTest.main(new String[0]);
        }
    }
}
