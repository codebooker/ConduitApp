package local.relay.voice;

import java.util.Arrays;
import java.nio.*;
import java.nio.file.*;
import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;

public final class WindowsEQTest {
    // Feed the real Windows recording path without opening a microphone or speaker.
    static void take(Conduit app,short[] raw,boolean skip)throws Exception{
        var test=app.audioTests;
        var end=new java.util.concurrent.CountDownLatch(1);
        var bytes=ByteBuffer.allocate(raw.length*2).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asShortBuffer().put(raw);
        var type=javax.sound.sampled.TargetDataLine.class;
        SwingUtilities.invokeAndWait(()->{
            app.desk.muted=false;
            test.capture.guard=()->new MicGuard(()->1L,()->1000L);
            test.capture.input=()->(javax.sound.sampled.TargetDataLine)java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(),new Class[]{type},(obj,method,args)->switch(method.getName()){
                    case "isOpen"->true;
                    case "open","start","stop","close"->null;
                    case "read"->{int n=(int)args[2];bytes.get((byte[])args[0],(int)args[1],n);yield n;}
                    case "available"->{
                        if(bytes.hasRemaining())yield 640;
                        end.countDown();yield 0;
                    }
                    default->throw new AssertionError(method);
                });
            test.start();
        });
        assert end.await(3,java.util.concurrent.TimeUnit.SECONDS);
        SwingUtilities.invokeAndWait(()->{
            app.desk.muted=true;
            test.release();
            if(skip)app.desk.settings.next.doClick(0);
        });
        var done=new java.util.concurrent.atomic.AtomicBoolean();
        for(int i=0;i<300&&!done.get();i++){
            Thread.sleep(10);
            SwingUtilities.invokeAndWait(()->done.set(!test.capturing));
        }
        assert done.get()&&app.session==null;
        if(!skip)assert Arrays.equals(test.sample,raw);
    }
    static void guided(short[] raw)throws Exception{
        var ref=new java.util.concurrent.atomic.AtomicReference<Conduit>();
        SwingUtilities.invokeAndWait(()->{
            try{ref.set(new Conduit());}catch(Exception ex){throw new RuntimeException(ex);}
            var app=ref.get();app.setSize(980,680);app.addNotify();
            app.desk.showPage(3);app.setupOpen=true;
            var guide=app.desk.settings;
            guide.advance();guide.advance();guide.advance();
        });
        var app=ref.get();var guide=app.desk.settings;
        try{
            take(app,raw,true);
            assert guide.stage==4&&!app.audioTests.calibrating;
            SwingUtilities.invokeAndWait(guide::previousStage);
            var clipped=raw.clone();clipped[0]=Short.MIN_VALUE;
            take(app,clipped,false);
            for(var mode:TransmitGain.Mode.values())assert app.prefs.get(mode.key(),null)==null;
            assert app.prefs.get(MicCalibration.AUTO,null)==null;
            take(app,raw,false);
            int db=MicCalibration.measure(raw,0,()->true).db;
            assert db!=MicCalibration.NONE&&app.prefs.getInt(MicCalibration.AUTO,99)==db;
            for(var mode:TransmitGain.Mode.values())assert app.prefs.getInt(mode.key(),99)==db;
            SwingUtilities.invokeAndWait(()->{
                guide.advance();guide.previousStage();assert !app.audioTests.calibrating;
                guide.endGuide();app.audioTests.eq.bands[1].setValue(5);
            });
            take(app,raw,false);
            assert app.audioTests.eq.saved()==0;
            SwingUtilities.invokeAndWait(()->app.audioTests.eq.save.doClick(0));
            assert app.audioTests.eq.saved()==0x50;
            for(var mode:TransmitGain.Mode.values())assert mode.read(app.prefs)==db;
            app.prefs.flush();
            System.out.println("PASS Windows capture release, skip, clipping, guided gain, manual EQ and retained gains");
        }finally{
            SwingUtilities.invokeAndWait(app::dispose);Conduit.profile.removeNode();
        }
    }
    static void check(short[] raw){
        short[] original=raw.clone();
        for(int eq:new int[]{0,0x32c,0x666,0x52a0232c}){
            var result=MicCalibration.measure(raw,eq,()->true);
            assert result.db>=-24&&result.db<=0:result.result;
            int profile=eq|4096;
            for(var v:AudioTests.Version.values()){
                var ref=v.mode==null?AudioTests.Version.BM:v;
                short[] pcm=AudioTests.render(raw,v,ref,result.db,false,()->true,profile);
                assert pcm!=null&&pcm.length>0:v;
                if(v==AudioTests.Version.ORIGINAL)assert Arrays.equals(raw,pcm);
                short[] filtered=AudioTests.render(raw,AudioTests.Version.FILTERED,ref,result.db,false,()->true,profile);
                for(short x:filtered)assert Math.abs((int)x)<=5827;
                try(var live=new PcmFilter.Trim(result.db,profile)){
                    assert Arrays.equals(filtered,PcmFilter.preview(raw,ref.choice,()->true));
                }
            }
            assert Arrays.equals(original,raw);
        }
    }
    static void frequencySweep(short[] raw){
        short[] original=raw.clone();
        for(int band=0;band<3;band++){
            int gain=6<<(4*band);
            int low=SpeechEQ.withIndex(gain,band,0);
            int high=SpeechEQ.withIndex(gain,band,SpeechEQ.LAST[band]);
            var ref=AudioTests.Version.BM;
            var a=AudioTests.render(raw,AudioTests.Version.FILTERED,ref,-6,false,()->true,low);
            var b=AudioTests.render(raw,AudioTests.Version.FILTERED,ref,-6,false,()->true,high);
            assert !Arrays.equals(a,b):band;
            for(int setting:new int[]{low,high}){
                var calibration=MicCalibration.measure(raw,setting,()->true);
                assert calibration.db!=MicCalibration.NONE:calibration.result;
                for(var version:AudioTests.Version.values()){
                    var mode=version.mode==null?ref:version;
                    var rendered=AudioTests.render(raw,version,mode,calibration.db,false,()->true,setting|4096);
                    assert rendered!=null&&rendered.length>0;
                    if(version==AudioTests.Version.ORIGINAL)assert Arrays.equals(original,rendered);
                    if(version==AudioTests.Version.FILTERED)
                        for(short x:rendered)assert Math.abs((int)x)<=5827;
                }
                assert Arrays.equals(original,raw);
            }
        }
        System.out.println("PASS each EQ band at both endpoints, all 12 previews on one unchanged take");
    }
    static void ui(short[] raw)throws Exception{
        FlatDarkLaf.setup();Skin.theme();
        Conduit app=new Conduit();
        try{
            app.setSize(980,680);app.addNotify();
            app.desk.showPage(3);
            var guide=app.desk.settings;
            var test=app.audioTests;
            app.setupOpen=true;
            guide.advance();guide.advance();guide.advance();
            assert test.visibleTest()&&test.calibrating&&app.session==null;
            app.validate();
            if(Boolean.getBoolean("conduit.previewEQ")){
                var image=new java.awt.image.BufferedImage(980,680,1);
                var g=image.createGraphics();app.desk.printAll(g);g.dispose();
                javax.imageio.ImageIO.write(image,"png",new java.io.File("build/eq.png"));
            }
            var eq=test.eq;
            eq.bands[0].setValue(-4);eq.bands[1].setValue(2);eq.bands[2].setValue(3);
            assert eq.profile()==0x32c&&eq.saved()==0;
            eq.centers[0].setSelectedIndex(0);
            eq.centers[1].setSelectedIndex(22);
            eq.centers[2].setSelectedIndex(40);
            int swept=eq.profile();
            assert SpeechEQ.index(swept,0)==0 && SpeechEQ.index(swept,1)==22 && SpeechEQ.index(swept,2)==40;
            assert eq.saved()==0;
            eq.setBands(0x32c);
            assert eq.profile()==0x32c;
            test.sample=raw;
            eq.reading=MicCalibration.measure(raw,eq.profile(),()->true);
            test.refresh();eq.trial.doClick(0);
            assert eq.previewProfile(eq.reading.db)==0x132c;
            eq.apply.doClick(0);
            assert eq.saved()==0x32c;
            for(var mode:TransmitGain.Mode.values()){
                assert mode.read(app.prefs)==eq.reading.db;
                assert MicCalibration.profile(app.prefs,mode.read(app.prefs))==0x132c;
            }
            guide.advance();assert guide.stage==4&&!test.calibrating;
            guide.endGuide();app.desk.showPage(0);
            assert test.sample==null&&app.session==null;
        }finally{app.dispose();Conduit.profile.clear();}
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsEQTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        short[] raw=new short[48000];
        assert MicCalibration.measure(raw,0,()->true).db==99;
        raw[64]=32767;
        assert MicCalibration.measure(raw,0,()->true).db==99;
        assert MicCalibration.measure(new short[320],0,()->true).db==99;
        for(int i=0;i<raw.length;i++)raw[i]=(short)(4000*Math.sin(.1*i)+1800*Math.sin(.24*i));
        check(raw);frequencySweep(raw);
        for(String file:args){
            var src=ByteBuffer.wrap(Files.readAllBytes(Path.of(file))).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] samples=new short[src.remaining()];
            for(int i=0;i<samples.length;i++)samples[i]=(short)(src.get()*.8);
            check(samples);
        }
        try{SwingUtilities.invokeAndWait(()->{try{ui(raw);}catch(Exception e){throw new RuntimeException(e);}});
            guided(raw);}
        catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.out.println("PASS Windows guided setup, saved EQ, all gains, original, filtered and all codec previews x "+(args.length+1)+" samples x 4 profiles");
        System.exit(0);
    }
}
