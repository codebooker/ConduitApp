package local.relay.voice;

import java.io.IOException;

/** One startup ceiling per physical control session, across screen and service owners. */
final class HandsetVolume {
    interface Port {
        void check()throws IOException;
        int maximum();
        int level();
        void set(int value);
        void pause()throws InterruptedException;
    }
    private volatile Object session=new Object();
    private volatile Object checked;
    void connected(){session=new Object();}
    boolean pending(){return checked!=session;}
    void prepare(Port port)throws IOException,InterruptedException{
        Object current=session;
        if(checked==current)return;
        port.check();
        int max=port.maximum(),limit=Math.max(1,max/2);
        // During the silent prime, allow 60 ms for a late Bluetooth restore.
        // Require consecutive low readings and allow one bounded correction
        // if the headset overwrites our initial write.
        int writes=0,nextWrite=0,quiet=0;
        for(int retry=0;retry<=15;retry++){
            int level=port.level();
            port.check();
            if(current!=session||max<1||level<0||level>max)throw new IOException("Check Motorola volume");
            if(level<=limit){
                quiet++;
                if(retry>=6&&quiet>=2){checked=current;return;}
            }else{
                if(writes<2&&(quiet>0||retry>=nextWrite)&&retry<15){
                    port.set(limit);
                    writes++;
                    nextWrite=retry+7;
                }
                quiet=0;
            }
            if(retry<15)port.pause();
        }
        throw new IOException("Lower Motorola volume and retry");
    }
}
