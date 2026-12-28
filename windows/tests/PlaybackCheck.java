package local.relay.voice;

import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;
import static local.relay.voice.AudioTests.Version.*;

// Run only on a Windows machine with a playback device. No mic or network needed.
public class PlaybackCheck {
    static Conduit app;
    static AudioTests page;
    static void await(String message)throws Exception{
        for(int i=0;i<400;i++){
            boolean[] ready={false};
            SwingUtilities.invokeAndWait(()->ready[0]=message.equals(page.state.getText())&&page.position>100);
            if(ready[0])return;
            if(page.state.getText().contains("failed"))break;
            Thread.sleep(20);
        }
        System.err.println(page.state.getText());
        throw new AssertionError("Playback did not start: "+message);
    }
    public static void main(String[] args)throws Exception{
        if(!Boolean.getBoolean("conduit.layoutTest")||!PlaybackCheck.class.desiredAssertionStatus())throw new AssertionError();
        try{
            SwingUtilities.invokeAndWait(()->{
                try{
                    System.loadLibrary("relay");FlatDarkLaf.setup();Skin.theme();app=new Conduit();app.volume=0;
                    app.setLocation(-5000,-5000);app.setVisible(true);app.setSize(980,680);
                    page=app.audioTests;app.desk.showPage(3);app.desk.settings.setSelectedComponent(page);
                    page.sample=new short[15*16000];page.choose(ORIGINAL);
                }catch(Exception e){throw new RuntimeException(e);}
            });
            await("Playing Original");
            Thread.sleep(1300);
            SwingUtilities.invokeAndWait(()->{
                assert page.position>1000;
                page.choose(BM);
                assert page.position==0;
            });
            await("Playing DMR");
            SwingUtilities.invokeAndWait(()->{assert page.position<700;});
            Thread.sleep(1700);
            SwingUtilities.invokeAndWait(()->{
                assert page.stop.isEnabled()&&page.selected==BM&&page.position>1000;
                var canvas=new java.awt.image.BufferedImage(app.getWidth(),app.getHeight(),java.awt.image.BufferedImage.TYPE_INT_RGB);
                var graphics=canvas.createGraphics();app.printAll(graphics);graphics.dispose();
                try{javax.imageio.ImageIO.write(canvas,"png",new java.io.File("build/offline-playing.png"));}catch(Exception ex){throw new RuntimeException(ex);}
                page.stop.doClick(0);
                assert page.sample.length==240000&&!page.processing&&!page.stop.isEnabled();
                assert page.state.getText().equals("Ready to compare");
            });
            page.worker.submit(()->{}).get(1,java.util.concurrent.TimeUnit.SECONDS);
            for(var version:AudioTests.Version.values()){
                SwingUtilities.invokeAndWait(()->{
                    page.choose(version);
                    assert page.position==0&&page.stop.isEnabled()&&app.volume==0;
                });
                await("Playing "+version.title);
                SwingUtilities.invokeAndWait(()->{
                    assert page.selected==version&&page.processing&&page.sample.length==240000;
                });
            }
            System.out.println("PASS all 12 offline choices started from zero on the Windows speaker at zero volume");
            SwingUtilities.invokeAndWait(()->{
                app.desk.showPage(0);assert page.sample==null&&app.session==null&&!app.replayAudio.active();
            });
            System.out.println("PASS restarted a 15-second silent sample from zero on codec change, stopped early, retained clip, cleared on Home");
            System.exit(0);
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
    }
}
