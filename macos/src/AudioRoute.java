package local.relay.voice;

import javax.sound.sampled.*;

final class AudioRoute {
    static DataLine.Info spec(boolean input){
        return new DataLine.Info(input?TargetDataLine.class:SourceDataLine.class,input?Session.IN:Session.OUT);
    }

    // Java Sound can invalidate every Mixer.Info when a Bluetooth endpoint comes or goes.
    // Match the saved name and direction against a fresh list at the point of use.
    static <T extends DataLine> T line(String name,Class<T> type)throws LineUnavailableException{
        boolean input=type==TargetDataLine.class;
        var request=type==Clip.class?new DataLine.Info(Clip.class,null):spec(input);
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
