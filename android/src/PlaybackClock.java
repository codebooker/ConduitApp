package local.relay.voice;

import java.util.Locale;

/** Each playback owns its cursor, so a cancelled worker cannot seek a newer clip. */
final class PlaybackClock {
    final int frames,rate;
    final String duration;
    private volatile int head;
    PlaybackClock(long bytes,int rate){
        if((rate!=8000&&rate!=16000)||bytes<=0||bytes%2!=0||bytes>rate*362L)
            throw new IllegalArgumentException("Invalid recording");
        frames=(int)(bytes/2);this.rate=rate;
        duration=Archive.duration(frames<rate?0:(frames+rate-1)/rate);
    }
    void update(int samples){head=Math.max(head,Math.min(frames,samples));}
    int progress(){return (int)(head*1000L/frames);}
    String label(){
        int seconds=head/rate;
        return String.format(Locale.US,"%d:%02d / %s",seconds/60,seconds%60,duration);
    }
}
