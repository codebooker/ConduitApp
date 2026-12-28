package local.relay.voice;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.prefs.Preferences;
import static local.relay.voice.SpeechModels.Model.*;

public class SpeechModelsTest {
    public static void main(String[] args)throws Exception{
        assert SpeechModels.recommend(2,16)==TINY;
        assert SpeechModels.recommend(8,4)==TINY;
        assert SpeechModels.recommend(4,8)==BASE;
        assert SpeechModels.recommend(12,8)==BASE;
        assert SpeechModels.recommend(12,16)==SMALL;
        assert SpeechModels.recommend(12,16,false)==TINY;
        assert SpeechModels.recommend(12,16,true)==SMALL;
        assert !SpeechEngine.load(false,()->{throw new AssertionError("Unsupported CPU loaded AVX2");});
        assert !SpeechEngine.load(true,()->{throw new UnsatisfiedLinkError("Unavailable");});
        var prefs=Preferences.userRoot().node("Conduit-test-"+UUID.randomUUID());
        var dir=Files.createTempDirectory("Conduit-models");
        try{
            var s=new SpeechModels(prefs,dir);
            assert s.target()==s.recommended&&s.active()==TINY;
            s.choice.setSelectedIndex(3);
            assert new SpeechModels(prefs,dir).target()==SMALL;
            try{s.store(BASE,new ByteArrayInputStream(new byte[50]),n->{});throw new AssertionError();}
            catch(IOException expected){assert !s.ready(BASE);}
            try(var files=Files.list(dir)){assert files.findAny().isEmpty();}
            if(args.length>0){
                s.fetch(BASE,n->{});
                assert s.active()==BASE;
                Thread.currentThread().interrupt();
                try{s.store(BASE,new ByteArrayInputStream(new byte[20]),n->{});throw new AssertionError();}
                catch(InterruptedIOException expected){assert s.ready(BASE);}
                finally{Thread.interrupted();}
                try(var input=Files.newInputStream(Path.of(args[0]))){s.store(SMALL,input,n->{});}
                assert s.active()==SMALL;
                s.choice.setSelectedIndex(1);assert s.active()==TINY;
                s.choice.setSelectedIndex(0);assert s.active()==s.recommended;
            }
            System.out.println("PASS model selection, fallback and integrity · "+s.recommended);
        }finally{
            prefs.removeNode();
            try(var files=Files.list(dir)){for(var file:files.toList())Files.delete(file);}
            Files.delete(dir);
        }
    }

}
