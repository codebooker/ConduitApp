package local.relay.voice;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Locale;

/** Use a local synthetic announcement, never a station recording. */
public class SpeechEngineTest {
    public static void main(String[] args)throws Exception{
        if(!SpeechEngineTest.class.desiredAssertionStatus())throw new AssertionError();
        boolean fallback=args.length==3&&args[2].equals("--baseline");
        boolean expected=!fallback&&SpeechEngine.capable();
        assert SpeechEngine.fast()==expected:"Unexpected transcription backend";
        Path path=Path.of(args[0]);
        var tiny=SpeechModels.Model.TINY;
        byte[] input=Files.readAllBytes(Path.of(args[1]));
        for(int rate:new int[]{16000,8000}){
            Path clip=Files.createTempFile("conduit-speech-", ".pcm");
            try(var verified=SpeechModels.verified(tiny,path)){
                byte[] pcm=new byte[input.length/(16000/rate)];
                for(int i=0;i<pcm.length;i+=2){
                    int j=i*(16000/rate);
                    pcm[i]=input[j];pcm[i+1]=input[j+1];
                }
                Files.write(clip,pcm);
                byte[] result=SpeechEngine.transcribe(args[0],clip.toString(),rate);
                String text=new String(result,StandardCharsets.UTF_8).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","");
                assert text.contains("batterypower")&&text.contains("netcontrol"):text;
                System.out.println("PASS "+rate+" Hz simulated radio speech via "+(expected?"AVX2":"baseline x64")+" Whisper");
            }finally{Files.deleteIfExists(clip);}
        }
        Path copy=Files.createTempFile("model-check-",".bin");
        try{
            Files.copy(path,copy,StandardCopyOption.REPLACE_EXISTING);
            var saved=Files.getLastModifiedTime(copy);
            try(var checked=SpeechModels.verified(tiny,copy)){}
            try(var file=new java.io.RandomAccessFile(copy.toFile(),"rw")){
                file.seek(512);int value=file.read();file.seek(512);file.write(value^1);
            }
            Files.setLastModifiedTime(copy,saved);
            assert Files.size(copy)==tiny.bytes&&Files.getLastModifiedTime(copy).equals(saved);
            try(var invalid=SpeechModels.verified(tiny,copy)){throw new AssertionError("substituted model accepted");}
            catch(java.io.IOException rejected){assert rejected.getMessage().contains("failed verification");}
        }finally{Files.deleteIfExists(copy);}
        System.out.println("PASS replaced equal-size equal-mtime model rejected before Whisper load");
    }
}
