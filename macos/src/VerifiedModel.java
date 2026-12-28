package local.relay.voice;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** The worker owns a bounded snapshot until Whisper releases its context. */
final class VerifiedModel {
    static ByteBuffer read(Arena arena,Path file,SpeechModels.Model model) throws IOException {
        try(var input=FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)){
            if(input.size()!=model.bytes)throw damaged(model);
            var bytes=arena.allocate(model.bytes,16).asByteBuffer();
            while(bytes.hasRemaining())if(input.read(bytes)<0)throw damaged(model);
            bytes.flip();
            var sha=MessageDigest.getInstance("SHA-256");
            sha.update(bytes.duplicate());
            if(!MessageDigest.isEqual(sha.digest(),HexFormat.of().parseHex(model.hash)))throw damaged(model);
            return bytes.asReadOnlyBuffer();
        }catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    private static IOException damaged(SpeechModels.Model model){
        return new IOException(model.title+" speech model failed verification. "+
            (model==SpeechModels.Model.TINY?"Reinstall Conduit.":"Download the model again in Settings."));
    }
}
