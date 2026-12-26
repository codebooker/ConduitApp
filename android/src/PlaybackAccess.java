package local.relay.voice;

/** A saved clip can use the chosen local speaker independently of radio setup. */
enum PlaybackAccess {
    PLAY(""), STOPPED("Start audio in Settings → Sound"),
    BUSY("Wait for idle audio"), HANDSET("Connect the Motorola or choose This device in Settings → Sound"),
    WAIT("Wait for the connection to finish");
    final String message;
    PlaybackAccess(String message){this.message=message;}
    static PlaybackAccess check(boolean stopped,boolean busy,boolean changing,boolean ready,boolean phone,boolean offline){
        if(stopped)return STOPPED;
        if(changing)return WAIT;
        if(busy)return BUSY;
        if(ready||phone&&offline)return PLAY;
        return phone?WAIT:HANDSET;
    }
}
