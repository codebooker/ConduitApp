package local.relay.voice;
import java.nio.file.*;
import java.lang.foreign.Arena;
import static local.relay.voice.SpeechModels.Model.TINY;
class VerifiedModelTest {
    public static void main(String[] args)throws Exception{
        System.loadLibrary("relay");
        var dir=Files.createTempDirectory("conduit-model-test");
        var model=dir.resolve("test.bin");
        var pcm=dir.resolve("quiet.pcm");
        try{
            Files.copy(Path.of(args[0]),model);
            Files.write(pcm,new byte[16000]);
            var time=Files.getLastModifiedTime(model);
            try(var arena=Arena.ofConfined()){
                var data=VerifiedModel.read(arena,model,TINY);
                assert data.isDirect()&&data.isReadOnly()&&data.remaining()==TINY.bytes;
                byte original=data.get(0);
                Files.write(model,new byte[]{(byte)~original},StandardOpenOption.WRITE);
                Files.setLastModifiedTime(model,time);
                assert data.get(0)==original;
                assert Journal.words(data,pcm.toString(),8000)!=null;
            }
            try(var arena=Arena.ofConfined()){
                VerifiedModel.read(arena,model,TINY);
                throw new AssertionError("accepted changed model");
            }catch(java.io.IOException expected){assert expected.getMessage().contains("verification");}
            System.out.println("PASS pinned Whisper buffer and equal-size, equal-time replacement");
        }finally{Files.deleteIfExists(pcm);Files.deleteIfExists(model);Files.deleteIfExists(dir);}
    }
}
