package local.relay.voice;
import java.nio.*;
import java.nio.file.*;
import java.util.Arrays;

final class MobileVoicePeerTest {
    static ByteBuffer bytes(String file)throws Exception{
        return ByteBuffer.wrap(Files.readAllBytes(Path.of(file))).order(ByteOrder.LITTLE_ENDIAN);
    }
    public static void main(String[] args)throws Exception{
        if(!MobileVoicePeerTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        var mic=bytes(args[0]).asShortBuffer();
        var peer=bytes(args[1]);
        for(int db:new int[]{0,-12})for(int words:new int[]{1,3,4,5}){
            mic.rewind();
            try(var trim=new TransmitGain.Trim(db);
                var tx=words>3?new YsfVoice(true,words==4):null;
                var rx=words>3?new YsfVoice(false,words==4):null){
                long encoder=words>3?0:Parrot.create(words==1);
                long decoder=words>3?0:words==1?Main.starDecoder():Main.newDecoder();
                try{
                    for(int packet=0;packet<60/words;packet++){
                        short[] input=new short[words*320],expected=new short[words*160];
                        mic.get(input);
                        byte[] wire=new byte[words*(words<=3?9:49)];
                        peer.get(wire);
                        for(int i=0;i<expected.length;i++)expected[i]=peer.getShort();
                        byte[] sent=tx==null?Parrot.encode(encoder,input):tx.microphone(input);
                        String key=words+" words, "+db+" dB, packet "+packet;
                        assert Arrays.equals(sent,wire):"TX "+key;
                        short[] actual=rx!=null?rx.decode(wire):words==1?Main.starFrame(decoder,wire):Main.chunk(decoder,wire);
                        assert Arrays.equals(actual,expected):"RX "+key;
                    }
                }finally{
                    if(encoder!=0)Parrot.free(encoder);
                    if(words==1)Main.freeStar(decoder);
                    if(words==3)Main.freeDecoder(decoder);
                }
            }
        }
        assert !peer.hasRemaining();
        System.out.println("PASS 480 Rust voice words and 76,800 decoded samples, Star, DMR, NXDN and YSF at 0 and -12 dB");
    }
}
