package local.relay.voice;

import java.util.Arrays;
import java.nio.*;
import java.nio.file.*;
import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;

public final class MacEQTest {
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
        }finally{app.dispose();Conduit.profile.removeNode();}
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacEQTest.class.desiredAssertionStatus())throw new AssertionError();
        System.loadLibrary("relay");
        short[] raw=new short[48000];
        assert MicCalibration.measure(raw,0,()->true).db==99;
        raw[64]=32767;
        assert MicCalibration.measure(raw,0,()->true).db==99;
        assert MicCalibration.measure(new short[320],0,()->true).db==99;
        for(int i=0;i<raw.length;i++)raw[i]=(short)(4000*Math.sin(.1*i)+1800*Math.sin(.24*i));
        check(raw);
        for(String file:args){
            var src=ByteBuffer.wrap(Files.readAllBytes(Path.of(file))).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            short[] samples=new short[src.remaining()];
            for(int i=0;i<samples.length;i++)samples[i]=(short)(src.get()*.8);
            check(samples);
        }
        try{SwingUtilities.invokeAndWait(()->{try{ui(raw);}catch(Exception e){throw new RuntimeException(e);}});}
        catch(Throwable e){e.printStackTrace();System.exit(1);}
        System.out.println("PASS Mac guided setup, saved EQ, all gains, original, filtered and all codec previews x "+(args.length+1)+" samples x 4 profiles");
        System.exit(0);
    }
}
