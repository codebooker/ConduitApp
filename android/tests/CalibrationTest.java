// Optional arguments are raw mono 16 kHz signed 16-bit little-endian speech files.
package local.relay.voice;
import java.nio.*;
import java.nio.file.*;
class CalibrationTest {
 public static void main(String[] args)throws Exception{
 int total=0;
 for(String path:args){
 byte[] bytes=Files.readAllBytes(Path.of(path));
 short[] input=new short[bytes.length/2];
 ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(input);
 for(int i=0;i<input.length;i++)input[i]=(short)(input[i]*.8);
 for(int profile:new int[]{0,0x666,0x32c,0x52a0232c}){
 MicSetup result=MicSetup.measure(input,profile,()->true);
 assert result.db!=99:result.result;
 try(PcmFilter.Trim trim=new PcmFilter.Trim(result.db,profile|4096)){
 for(int mode:new int[]{2,3,4,5}){
 short[] out=PcmFilter.preview(input,mode,()->true);
 for(short sample:out)assert Math.abs((int)sample)<=5827;
 total++;
 }
 }
 }
 }
 short[] bad=new short[40000];
 assert MicSetup.measure(bad,0,()->true).db==99;
 bad[200]=32767;
 assert MicSetup.measure(bad,0,()->true).db==99;
 assert MicSetup.measure(new short[100],0,()->true).db==99;
 System.out.println("Android PASS "+total+" profiles and packet sizes, peak protection, invalid samples");
 }
}
