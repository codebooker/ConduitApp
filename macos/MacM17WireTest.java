package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.nio.file.*;
import java.util.*;
import java.util.zip.CRC32;
import javax.swing.SwingUtilities;

/** Replay the mobile team's step packets through Session, including the live and replay paths. */
public final class MacM17WireTest {
    static void check(Conduit app,String source,long highCrc,long lowCrc,int lost)throws Exception{
        var packets=Files.readAllLines(Path.of("tests/m17-"+source+".hex"));
        assert packets.size()==120;
        for(boolean light:new boolean[]{false,true})for(boolean high:new boolean[]{true,false}){
            app.prefs.putBoolean("lighterRx",light);
            var s=new Session(app,true,QuickTune.Mode.M17);
            s.link=MacCallerLevelTest.radio(s);
            var crc=new CRC32();
            double[] power=new double[2];
            int peak=0;
            var live=new java.io.ByteArrayOutputStream();
            try{
                s.station("N0ABC");
                for(int i=0;i<60;i++){
                    byte[] bits=HexFormat.of().parseHex(packets.get((high?0:60)+i));
                    crc.update(bits);
                    // Omit either side of the loud-to-quiet transition. Keep
                    // the real Codec2 predictor, voicing flags and repair fade.
                    s.audio(1234567,i==lost?new byte[0]:bits);
                    short[] pcm=s.queue.remove().samples();
                    assert pcm.length==320&&s.queue.isEmpty()&&s.high==high;
                    live.writeBytes(app.voiceOutput(pcm));
                    for(short sample:pcm){
                        peak=Math.max(peak,Math.abs((int)sample));
                        if(i%30>=10)power[i/30]+=sample*sample;
                    }
                }
                assert crc.getValue()==(high?highCrc:lowCrc);
                assert s.signal.filledMs()==(lost<0?0:40);
                assert s.clip.size()==60*640;
                assert s.drops==0&&Arrays.equals(live.toByteArray(),app.voiceOutput(s.clip.toByteArray()));
                double residual=10*Math.log10(power[0]/power[1]);
                System.out.printf(Locale.ROOT,"Session %s %d %s loss %d residual %.3f dB peak %d%n",
                    source,high?3200:1600,light?"lighter":"normal",lost,residual,peak);
                assert peak<=7095&&Math.abs(residual)<2;
            }finally{s.audio(0,null);s.link.discardUnstarted();}
        }
    }
    // Optional binary fixture from Android test.sh --m17-replies, using
    // the same 320-sample rows checked by the Swift playback test.
    static void mobile(Conduit app,Path path)throws Exception{
        var rows=java.nio.ByteBuffer.wrap(Files.readAllBytes(path)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int count=0;
        var s=new Session(app,true,QuickTune.Mode.M17,()->0);
        s.link=MacCallerLevelTest.radio(s);s.stream=1;
        try{
            while(rows.hasRemaining()){
                s.high=rows.get()==16;
                int mask=rows.get();
                s.leveling=new ReceiveLevel(rows.get()!=0,s.high);
                s.tail.clear();
                short[][] data=new short[4][320];
                for(var block:data)for(int j=0;j<320;j++)block[j]=rows.getShort();
                for(int j=0;j<5;j++){s.offer(data[0],false);s.queue.remove();}
                s.offer(new short[320],true);s.queue.remove();
                s.offer(data[1],false,mask,s.radioPlaybackGuard());
                assert Arrays.equals(data[2],s.queue.remove().samples()):"mobile reply "+count;
                short[] loud=new short[320];
                for(int i=0;i<320;i++)loud[i]=(short)Math.round(26000*Math.sin(i*Math.PI/10));
                s.offer(loud,false);
                assert Arrays.equals(data[3],s.queue.remove().samples()):"loud return "+count;
                count++;
            }
            assert count>=500;
            System.out.println("PASS Mac matches "+count+" Android and Swift M17 replies and returns");
        }finally{s.link.discardUnstarted();}
    }
    // Android-generated decoder PCM. Includes the real faded join, so
    // compare only gain processing and do not run the repair twice.
    static void vowels(Path path)throws Exception{
        var rows=java.nio.ByteBuffer.wrap(Files.readAllBytes(path)).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int count=0;
        while(rows.hasRemaining()){
            boolean high=rows.get()==16;
            int mask=rows.get();
            var level=new ReceiveLevel(rows.get()!=0,high);
            short[][] data=new short[4][320];
            for(var block:data)for(int j=0;j<block.length;j++)block[j]=rows.getShort();
            for(int j=0;j<5;j++)level.apply(data[0],mask);
            level.concealed(data[1]);
            assert Arrays.equals(data[3],level.apply(data[2],mask)):"M17 vowel "+count;
            count++;
        }
        assert count>800;
        System.out.println("PASS Mac matches "+count+" repeated M17 vowels across one lost packet");
    }
    static void boundary(Conduit app){
        for(boolean high:new boolean[]{false,true})for(boolean enabled:new boolean[]{false,true}){
            var s=new Session(app,true,QuickTune.Mode.M17,()->0);
            s.link=MacCallerLevelTest.radio(s);
            s.stream=1;s.high=high;app.leveling=enabled;
            try{
                short[] prior=new short[320];
                prior[319]=2300;
                s.offer(prior,false);s.queue.remove();
                s.offer(new short[320],true);
                var fill=s.queue.remove().samples();
                assert fill[0]>0&&fill[23]==0;
                s.offer(new short[320],true);
                assert Arrays.equals(s.queue.remove().samples(),new short[320]);
                short[] raw=new short[320];
                Arrays.fill(raw,(short)2400);
                raw[0]=Short.MIN_VALUE;raw[40]=20000;
                short[] copy=raw.clone();
                s.offer(raw,false);
                var joined=s.queue.remove().samples();
                assert Arrays.equals(copy,raw)&&joined[0]==0;
                assert s.signal.highest==32768&&s.signal.fullScale==1&&s.signal.filledMs()==80;
                if(!enabled){
                    for(int i=1;i<=24;i++)assert joined[i]==100*i;
                    assert high?joined[40]==20000:joined[40]<13500;
                }
                s.offer(new short[320],true);s.queue.remove();
                s.tail.clear();
                assert !s.tail.fading;
                s.offer(prior,false);
                assert !s.tail.fading;
            }finally{s.link.discardUnstarted();}
        }
        System.out.println("PASS M17 raw meter, single repair and 3 ms join with leveling on and off");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacM17WireTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{
                FlatDarkLaf.setup();Skin.theme();
                try{
                    var app=new Conduit();
                    try{
                        app.leveling=true;app.volume=100;app.playbackGain=0;
                        boundary(app);app.leveling=true;
                        if(args.length>0)mobile(app,Path.of(args[0]));
                        if(args.length>1)vowels(Path.of(args[1]));
                        for(int lost:new int[]{-1,29,30}){
                            check(app,"step",0x515f66ceL,0x35684aa0L,lost);
                            check(app,"mac",0x5dd520c3L,0x30999f97L,lost);
                            check(app,"rs60",0x651b7320L,0xfb8cd236L,lost);
                        }
                    }finally{app.dispose();Conduit.profile.removeNode();}
                }catch(Exception e){throw new RuntimeException(e);}
            });
            System.out.println("PASS 36 Mac live and replay M17 steps with and without loss from Windows, Mac and RS60");
            System.exit(0);
        }catch(Throwable t){t.printStackTrace();System.exit(1);}
    }
}
