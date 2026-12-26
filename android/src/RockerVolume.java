package local.relay.voice;

/** A single orange hold. Only changes observed after a confirmed reset are gestures. */
final class RockerVolume implements AutoCloseable {
    interface Port {
        int level();
        int maximum();
        boolean connected();
        void set(int value);
        void pause() throws Exception;
    }
    static final class Unavailable extends Exception {}
    private final Port port;
    private final int saved,anchor;
    private boolean restore,armed,closed;

    RockerVolume(Port port){
        this.port=port;
        saved=port.level();
        int max=port.maximum();
        // Keep the RS60's established margins where there is enough range.
        anchor=max<2||saved<0||saved>max?-1:
            max>=5?Math.min(max-2,Math.max(3,saved)):Math.min(max-1,Math.max(1,saved));
    }
    void center()throws Exception{
        armed=false;
        if(closed||anchor<0||!port.connected())throw new Unavailable();
        if(port.level()!=anchor){
            // Even if the write is delayed, cleanup must queue the original level.
            restore=true;
            port.set(anchor);
            for(int i=0;;i++){
                if(!port.connected())throw new Unavailable();
                if(port.level()==anchor)break;
                if(i==20)throw new Unavailable();
                port.pause();
            }
        }
        restore=anchor!=saved;
        armed=true;
    }
    boolean changed(){return armed&&port.connected()&&port.level()!=anchor;}
    int direction()throws Unavailable{
        if(!armed||!port.connected())throw new Unavailable();
        int step=Integer.compare(port.level(),anchor);
        if(step!=0){armed=false;restore=true;}
        return step;
    }
    public void close(){
        if(closed)return;
        closed=true;armed=false;
        if(restore&&port.connected())port.set(saved);
    }
}
