package local.relay.voice;

/** Identical simulated monotonic clock and probe sequence for all three Java clients. */
public class DmrPingTest implements Master.Listener {
    long clock = 1000;
    public long elapsedTimeMs(){ return clock; }
    public void online(){ throw new AssertionError(); }
    public void audio(int source, byte[] frames){ throw new AssertionError(); }
    public void failed(String reason){ throw new AssertionError(reason); }

    void run(Destination.Network network) {
        var radio = new Master("N0ABC",network==Destination.Network.BM?1234567:123456701,
            "127.0.0.1",62031,network.group(91),new byte[]{1},this);
        assert radio.dmrPingText()==null;
        radio.connected=true;
        var dial=radio.new DmrDial();
        assert radio.dmrPingText().equals("Waiting for reply");
        assert !dial.takePong();
        dial.beginProbe();
        dial.receipt=clock+42;
        clock+=100; // scheduling delay must not count toward RTT
        assert dial.takePong() && radio.dmrPingText().equals("42 ms");
        assert !dial.takePong();
        dial.beginProbe();
        clock+=5000;
        dial.beginProbe();
        dial.receipt=++clock;
        assert dial.takePong() && radio.dmrPingText().equals("42 ms");
        clock+=6500;
        assert radio.dmrPingText().equals("Waiting for reply");
        dial.beginProbe();
        radio.requireAckAfter(++clock);
        dial.receipt=++clock;
        assert dial.takePong() && radio.dmrPingText().equals("Waiting for reply");
        dial.beginProbe();
        dial.receipt=clock;
        assert dial.takePong() && radio.dmrPingText().equals("<1 ms");
        dial.subscribed();
        assert radio.dmrPingText().equals("Waiting for reply");
        radio.connected=false;
        assert radio.dmrPingText()==null;
    }
    public static void main(String[] args) {
        for(var network:Destination.Network.values()) new DmrPingTest().run(network);
        System.out.println("PASS DMR ping, duplicate, delayed, handoff and reset checks");
    }
}
