package local.relay.voice;

import java.nio.file.Path;

/** The radio DLL always contains an x64-compatible transcription engine. */
final class SpeechEngine {
    private static native boolean supported();
    private static native byte[] accelerated(String model,String path,int rate);

    static boolean capable(){
        try{
            System.loadLibrary("relay");
            return supported();
        }catch(UnsatisfiedLinkError unavailable){return false;}
    }
    static boolean load(boolean compatible, Runnable loader){
        if(!compatible)return false;
        try{loader.run();return true;}
        catch(UnsatisfiedLinkError|SecurityException unavailable){return false;}
    }
    // Resolve the optional DLL only on the transcription worker. Never map
    // optimized native code before testing the CPU and OS on this machine.
    private static final class Engine {
        static final boolean fast=load(capable(),()->System.load(
            Path.of(System.getProperty("java.library.path"),"ConduitSpeechAVX2.dll").toAbsolutePath().toString()));
    }
    static boolean fast(){return Engine.fast;}
    static byte[] transcribe(String model,String path,int rate){
        if(fast()){
            try{return accelerated(model,path,rate);}
            catch(UnsatisfiedLinkError incompatible){/* Missing JNI export. */}
        }
        return Journal.words(model,path,rate);
    }
}
