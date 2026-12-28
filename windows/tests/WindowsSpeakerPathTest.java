package local.relay.voice;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.*;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import javax.sound.sampled.*;
import javax.swing.SwingUtilities;
import static local.relay.voice.IaxFrame.*;
import static local.relay.voice.IaxLoopbackTest.*;
import static local.relay.voice.WindowsBackgroundTest.await;

/** Local receive-only IAX call through Session.start and the Windows speaker worker. */
final class WindowsSpeakerPathTest implements LiveOutput.Factory {
    private final ByteArrayOutputStream accepted=new ByteArrayOutputStream();
    private volatile SourceDataLine endpoint;
    private volatile int opens;
    public SourceDataLine get()throws LineUnavailableException{
        var real=AudioRoute.line(null,SourceDataLine.class);
        endpoint=real;opens++;
        return (SourceDataLine)Proxy.newProxyInstance(getClass().getClassLoader(),new Class[]{SourceDataLine.class},
            (proxy,method,args)->{
                if(method.getName().equals("write")){
                    int length=(int)args[2];
                    // Exercise the real buffer and its backpressure without playing a tone.
                    int wrote=real.write(new byte[length],0,length);
                    if(wrote>0)accepted.write((byte[])args[0],(int)args[1],wrote);
                    return wrote;
                }
                try{return method.invoke(real,args);}
                catch(InvocationTargetException failure){throw failure.getCause();}
            });
    }
    static double energy(byte[] pcm){
        var samples=ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        double power=0;
        while(samples.hasRemaining()){double x=samples.get();power+=x*x;}
        return power;
    }
    static void run(Conduit app)throws Exception{
        for(var codec:IaxCodec.values()){
            run(app,codec,false);
            run(app,codec,true);
        }
    }
    static void run(Conduit app,IaxCodec codec,boolean loss)throws Exception{
        var output=new WindowsSpeakerPathTest();
        try(var server=new DatagramSocket(0,InetAddress.getByName("127.0.0.1"))){
            server.setSoTimeout(4000);
            var radio=new Session(app,true,QuickTune.Mode.IAX,output);
            String host="127.0.0.1:"+server.getLocalPort();
            var node=new IaxNode(Destination.iaxCode("12345"),host,"fixture","12345","iaxrpt");
            var master=radio.link=new Master("N0ABC",node,new byte[]{1},radio);
            SwingUtilities.invokeAndWait(()->{
                app.station.mode.setSelectedIndex(QuickTune.Mode.IAX.ordinal());
                app.station.target.setText("12345");app.station.host.setText(host);
                app.speaker=null;app.leveling=true;app.volume=100;app.playbackGain=0;
                app.session=radio;radio.start();
            });
            try{
                int local=incoming(server);
                send(server,full(567,local,1,0,1,IAX,ACCEPT,new Elements().number(9,codec.mask,4).bytes()));
                assert read(server).command(ACK);
                send(server,full(567,local,2,1,1,CONTROL,ANSWER,EMPTY));
                assert read(server).command(ACK);
                await(()->radio.online,"speaker path login");
                assert master.iax.format==codec;
                var window=new BackgroundReply(radio);
                int seq=2,frames=40,bytes=frames*320;
                double[] before=new double[2],after=new double[2];
                // A conference bridge can switch speakers without sending UNKEY.
                // Keep the codec and gain histories intact on the third turn.
                int firstTurn=loss?2:0;
                for(int turn=firstTurn;turn<3;turn++)try(var gsm=codec==IaxCodec.GSM?new GsmVoice():null){
                    byte[] previous=app.lastAudio;
                    // The mini-frame timestamp wraps in the first 800 ms.
                    int base=turn==2?65000:1000+turn*1500,count=turn==2?frames*3:frames;
                    int offset=(turn-firstTurn)*bytes;
                    send(server,full(567,local,base,seq++,1,CONTROL,KEY,EMPTY));
                    assert read(server).command(ACK);
                    long start=System.nanoTime();
                    for(int i=0;i<count;i++){
                        int gain=(turn==2?i/frames:turn)==1?2000:16000;
                        short[] pcm=new short[160];
                        for(int j=0;j<pcm.length;j++){
                            double t=((i%frames)*160+j)/8000.0,phase=2*Math.PI*(138*t+12*t*t);
                            pcm[j]=(short)(gain*(.6*Math.sin(phase)+.2*Math.sin(3*phase)+.12*Math.sin(7*phase)));
                        }
                        var payload=gsm==null?codec.law.encode(pcm):gsm.encodeFrame(pcm);
                        var decoded=gsm==null?codec.law.decode(payload):gsm.decodeFrames(payload);
                        if(turn<2)before[turn]+=energy(Session.pcm(decoded,100));
                        TimeUnit.NANOSECONDS.sleep(start+i*20_000_000L-System.nanoTime());
                        if(i==0){
                            send(server,full(567,local,base,seq++,1,VOICE,codec.mask,payload));
                            assert read(server).command(ACK);
                        }else if(!loss||i%frames!=0)send(server,mini(567,base+i*20,payload));
                        if(turn<2&&i==19)window.change(0,turn==0);
                        if(turn==2&&(i==frames||i==2*frames))window.change(0,i==frames);
                    }
                    send(server,full(567,local,base+count*20,seq++,1,CONTROL,UNKEY,EMPTY));
                    assert read(server).command(ACK);
                    int end=offset+count*320;
                    await(()->output.accepted.size()>=end&&radio.speaker.isEmpty(),"speaker writes and UNKEY");
                    await(()->app.lastAudio!=null&&app.lastAudio!=previous,"published replay");
                    byte[] actual=Arrays.copyOfRange(output.accepted.toByteArray(),offset,end);
                    assert Arrays.equals(app.lastAudio,actual):"Turn "+turn+" replay "+(app.lastAudio==null?-1:app.lastAudio.length)+
                        " accepted "+output.accepted.size()+" drops "+radio.drops+" stream "+radio.stream+
                        " mismatch "+(app.lastAudio==null?-1:Arrays.mismatch(app.lastAudio,actual));
                    assert output.accepted.size()==end&&radio.drops==0&&radio.stream==turn-firstTurn+1;
                    assert radio.signal.filledMs()==(loss?40:0):radio.signal.filledMs();
                    window.connected();
                    if(turn<2)after[turn]=energy(actual);
                    else{
                        double[] settled=new double[3];
                        for(int i=0;i<3;i++)
                            settled[i]=energy(Arrays.copyOfRange(actual,i*bytes+bytes/2,(i+1)*bytes));
                        double fall=10*Math.log10(settled[0]/settled[1]);
                        double rise=10*Math.log10(settled[2]/settled[1]);
                        double spread=10*Math.log10(Arrays.stream(settled).max().orElseThrow()/Arrays.stream(settled).min().orElseThrow());
                        System.out.printf(java.util.Locale.ROOT,"IAX %s continuous 18 dB steps, %d ms repaired, settled residual %.2f / %.2f dB, spread %.2f dB%n",
                            codec,radio.signal.filledMs(),fall,rise,spread);
                        assert spread<3;
                    }
                }
                await(()->output.endpoint.getLongFramePosition()>=frames*320,"Windows playback cursor");
                assert output.opens==1&&!radio.playback.missing;
                if(loss)System.out.println("PASS IAX "+codec+" timestamp wrap, missing minis 40 and 80, exact 120-frame replay");
                else{
                    double input=10*Math.log10(before[0]/before[1]),result=10*Math.log10(after[0]/after[1]);
                    assert input>17&&Math.abs(result)<3:input+" -> "+result;
                    System.out.printf(java.util.Locale.ROOT,"PASS IAX %s, one Windows speaker, 200 silent frames, exact replay, %.2f dB to %.2f dB across minimize and restore%n",codec,input,Math.abs(result));
                }
            }finally{
                SwingUtilities.invokeAndWait(()->{app.session=null;radio.stop();});
                master.join(3000);
            }
            assert !master.isAlive()&&read(server).command(HANGUP);
            await(()->!output.endpoint.isOpen(),"speaker close");
        }
    }
}
