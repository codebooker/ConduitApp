package local.relay.voice;

/** Offline audio prerequisites. No action here changes the output or joins a network. */
enum AudioRecovery {
    MIC("Allow microphone"), COMPANION("Resume companion"), PHONE("Start audio"),
    HANDSET("Start handset"), ISSUE("Check Motorola setup"), WAIT("Waiting for Kodiak"),
    READY("Continue to login");

    final String label;
    AudioRecovery(String label){this.label=label;}
    static AudioRecovery next(boolean mic,boolean ready,boolean companion,boolean phone,
                              boolean stopped,boolean linked,boolean issue){
        if(!mic)return MIC;
        if(ready&&!stopped)return READY;
        if(companion)return COMPANION;
        if(phone)return PHONE;
        if(!stopped&&linked)return WAIT;
        if(!stopped&&issue)return ISSUE;
        return HANDSET;
    }
}
