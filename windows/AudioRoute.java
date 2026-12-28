package local.relay.voice;

import javax.sound.sampled.*;
import java.util.ArrayList;
import java.util.List;

final class AudioRoute {
    record Devices(List<String> inputs,List<String> outputs){}
    private static final RouteProbe<Devices> mixers=new RouteProbe<>("Conduit audio devices ",3000);
    static Devices discover(){
        // Keep duplicate mixer names for identity checks. Only the Sound
        // dropdowns may collapse duplicates for display.
        var inputs=new ArrayList<String>();
        var outputs=new ArrayList<String>();
        var input=spec(true);
        var output=spec(false);
        for(var info:AudioSystem.getMixerInfo()){
            try{
                var mixer=AudioSystem.getMixer(info);
                if(mixer.isLineSupported(input))inputs.add(info.getName());
                if(mixer.isLineSupported(output))outputs.add(info.getName());
            }catch(IllegalArgumentException changed){/* Removed during discovery. */}
        }
        return new Devices(List.copyOf(inputs),List.copyOf(outputs));
    }
    static Devices scan(java.util.function.Supplier<Devices> lookup){
        try{return mixers.read(lookup);}
        catch(java.io.IOException unavailable){return null;}
    }
    static native long defaultSpeaker();
    private static final RouteProbe<Boolean> pinned=new RouteProbe<>("Conduit selected speaker ",350);
    static boolean hasSpeaker(String name){
        var request=spec(false);
        for(var info:AudioSystem.getMixerInfo()){
            if(name.equals(info.getName())&&AudioSystem.getMixer(info).isLineSupported(request))return true;
        }
        return false;
    }
    static boolean removed(String name,java.util.function.Predicate<String> present){
        try{return !pinned.read(()->present.test(name));}
        catch(java.io.IOException unavailable){return false;} // A stalled scan cannot prove removal.
    }
    private static final RouteProbe<Long> speakers=new RouteProbe<>("Conduit default speaker ",150);
    static Long snapshot(java.util.function.LongSupplier lookup){
        try{return speakers.read(lookup::getAsLong);}
        catch(java.io.IOException unavailable){return null;}
    }
    static final class DefaultWatch {
        private Long previous;
        DefaultWatch(Long initial){previous=initial;}
        boolean update(Long next,boolean usingDefault){
            // A timeout says nothing about an otherwise working speaker.
            // If startup timed out, refresh once on the first known endpoint.
            if(next==null)return false;
            boolean changed=!next.equals(previous);
            previous=next;
            return changed&&usingDefault;
        }
    }
    static DataLine.Info spec(boolean input){
        return new DataLine.Info(input?TargetDataLine.class:SourceDataLine.class,input?Session.IN:Session.OUT);
    }

    // Java Sound can invalidate every Mixer.Info when a Bluetooth endpoint comes or goes.
    // Match the saved name and direction against a fresh list at the point of use.
    static <T extends DataLine> T line(String name,Class<T> type)throws LineUnavailableException{
        boolean input=type==TargetDataLine.class;
        var request=spec(input);
        for(int attempt=0;attempt<2;attempt++){
            try{
                if(name==null)return type.cast(AudioSystem.getLine(request));
                for(var info:AudioSystem.getMixerInfo()){
                    if(!info.getName().equals(name))continue;
                    var mixer=AudioSystem.getMixer(info);
                    if(mixer.isLineSupported(request))return type.cast(mixer.getLine(request));
                }
            }catch(IllegalArgumentException|LineUnavailableException changed){
                // Repeat discovery once if the list changed before getLine.
            }
        }
        throw new LineUnavailableException((input?"Mic":"Speaker")+" unavailable · Check Sound");
    }
}
