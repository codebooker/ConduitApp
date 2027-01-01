package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.io.ByteArrayOutputStream;
import java.nio.*;
import java.util.*;
import javax.swing.SwingUtilities;

/** Change level before encoding, then measure the Windows live and replay output. No devices or network. */
final class WindowsCallerLevelTest {
    static Master radio(Session s){
        String call="N0ABC";
        return switch(s.mode){
            case BRANDMEISTER->new Master(call,1234567,"127.0.0.1",62031,91,new byte[]{1},s);
            case TGIF,FREE,SYSTEM_X,ADN->new Master(call,123456701,"127.0.0.1",62031,s.mode.network.group(91),new byte[]{1},s);
            case DSTAR->new Master(call,"REF001",'C',"127.0.0.1",20001,s);
            case YSF->new Master(call,Destination.ysfCode("12345"),s);
            case NXDN->new Master(call,1234,Destination.nxdnCode("65000"),s);
            case P25->new Master(call,1234567,Destination.p25Code("10200"),s);
            case M17->new Master(call,new M17Hosts.Entry(new String[]{"M17-M17","C","127.0.0.1","17000","US","Test"}),'C',s);
            case ECHOLINK->new Master(call,Destination.echoCode("123456"),new byte[0],s);
            case IAX->new Master(call,new IaxNode(Destination.iaxCode("12345"),"127.0.0.1:4569","test","12345","iaxrpt"),new byte[]{1},s);
            case NODE->new Master(call,new IaxNode(Destination.nodeCode("12345"),(NodeLease.Registry)new WindowsIaxHandoffTest.Access()),null,s);
            case ASL->new Master(call,new IaxNode(Destination.aslCode("12345"),(AslRoute.Access)new WindowsIaxHandoffTest.Access()),null,s);
        };
    }
    static short[] phrase(boolean low){
        // 2.4 s is an integral number of packets on every tested path.
        short[] pcm=new short[38400];
        var noise=new Random(43);
        double phase=0;
        for(int i=0;i<pcm.length;i++){
            double t=i/16000.,part=t*5%1;
            phase+=2*Math.PI*(low?78+8*Math.sin(6*t):143+26*Math.sin(4*t))/16000;
            if(part>.88||i/3200==7)continue;
            double envelope=Math.sin(part*Math.PI/.88)*(.7+.3*Math.cos(13*t));
            double vowel=.58*Math.sin(phase)+.21*Math.sin(3*phase)+.17*Math.sin(5*phase)+.14*Math.sin(12*phase);
            pcm[i]=(short)Math.round(18000*envelope*(part<.12?.14*noise.nextGaussian():vowel));
        }
        return pcm;
    }
    static double turn(Session s,short[] speech,int db,boolean alternate,boolean step){
        s.station(db==0?"K1ABC":"N0XYZ");
        var live=new ByteArrayOutputStream();
        int frame=s.link.interval()*16;
        try(var tx=new Session.Encoder(s.link);
            var low=s.link.m17!=null&&alternate?new Codec2(false,true):null;
            var gsm=s.link.el!=null?new GsmVoice():null;
            var filter=gsm!=null?new PcmFilter():null){
            for(int at=0;at<speech.length;at+=frame){
                short[] input=Arrays.copyOfRange(speech,at,at+frame);
                int gain=step?Math.min(0,at<speech.length/2?db:-db):db;
                double scale=Math.pow(10,gain/20.);
                for(int i=0;i<input.length;i++)input[i]=(short)Math.round(input[i]*scale);
                if(gsm!=null){
                    short[] decoded=gsm.decodeFrames(gsm.encodeFrame(filter.microphone(input)));
                    s.echoAudio(IaxLink.pack(decoded),0,s.elapsedTimeMs());
                }else if(s.link.iax!=null){
                    var law=alternate?G711.ALAW:G711.ULAW;
                    var pcm=IaxLink.unpack(tx.encode(input));
                    s.audio(0,IaxLink.pack(law.decode(law.encode(pcm))));
                }else s.audio(1234567,low!=null?low.microphone(input):tx.encode(input));
                var block=s.queue.remove();
                assert block.samples().length==frame/2&&s.queue.isEmpty()&&block.id()==s.stream;
                live.writeBytes(s.ui.voiceOutput(block.samples()));
            }
            byte[] rendered=live.toByteArray();
            assert rendered.length==speech.length&&Arrays.equals(rendered,s.ui.voiceOutput(s.clip.toByteArray()));
            var pcm=ByteBuffer.wrap(rendered).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            double sum=0,first=0,second=0;
            while(pcm.hasRemaining()){
                int index=pcm.position();
                int sample=pcm.get();
                assert Math.abs(sample)<=7095:sample;
                sum+=sample*sample;
                // Compare the last 800 ms of identical 1.2 s phrases, after
                // 400 ms for the encoder, decoder and gain to settle.
                if(step&&index%(pcm.capacity()/2)>=3200){
                    if(index<pcm.capacity()/2)first+=sample*sample;else second+=sample*sample;
                }
            }
            assert sum>0&&s.drops==0;
            if(step)return Math.abs(10*Math.log10(second/first));
            return 10*Math.log10(sum/pcm.capacity()/(32768.*32768));
        }finally{s.audio(0,null);}
    }
    static void check(Conduit app,QuickTune.Mode mode,boolean alternate,DoubleSummaryStatistics all){
        var s=new Session(app,true,mode);
        s.link=radio(s);
        try{
            var levels=new DoubleSummaryStatistics();
            var shortCalls=new DoubleSummaryStatistics();
            var changes=new DoubleSummaryStatistics();
            for(boolean low:new boolean[]{false,true}){
                var speech=phrase(low);
                int frame=s.link.interval()*16;
                var syllable=Arrays.copyOf(speech,((3200+frame-1)/frame)*frame);
                for(int db:new int[]{0,-18,-6,-12}){
                    levels.accept(turn(s,speech,db,alternate,false));
                    shortCalls.accept(turn(s,syllable,db,alternate,false));
                }
                System.arraycopy(speech,0,speech,speech.length/2,speech.length/2);
                for(int db:new int[]{-18,18})changes.accept(turn(s,speech,db,alternate,true));
            }
            double brief=shortCalls.getMax()-shortCalls.getMin();
            System.out.printf(Locale.ROOT,"%s short calls %.2f dB spread, 18 dB step residual %.2f dB%n",
                mode,brief,changes.getMax());
            assert shortCalls.getCount()==8&&brief<4:brief;
            assert changes.getCount()==4&&changes.getMax()<2:changes;
            double spread=levels.getMax()-levels.getMin();
            System.out.printf(Locale.ROOT,"%s %s %.2f to %.2f dBFS, %.2f dB spread%n",mode.name(),
                mode==QuickTune.Mode.M17?(alternate?"1600":"3200"):s.link.iax!=null?(alternate?"A-law":"mu-law"):"",
                levels.getMin(),levels.getMax(),spread);
            assert levels.getCount()==8&&spread<3:spread;
            all.combine(levels);
        }finally{s.link.discardUnstarted();}
    }
    // Only an uninterrupted decay of matching polarity may inherit the
    // previous packet's attenuation. Even one concealed IAX sample ends it.
    static short[] repairedClick(int sign,int gap){
        var level=new ReceiveLevel();
        var meter=new RadioSignal();var raw=new RadioSignal();
        var pre=new short[160];var first=new short[160];
        for(int j=0;j<160;j++){
            pre[j]=(short)(1400*Math.cos(j*Math.PI/20));
            first[j]=(short)(sign*9000*Math.exp(-Math.pow((j-157)/3.0,2)));
        }
        for(int j=0;j<15;j++)level.apply(pre);
        Session.measure(meter,level,first,true,false);
        assert Session.measure(raw,level,first,false,false)==first;
        assert raw.highest==meter.highest&&RadioSignal.original(raw.averages())==RadioSignal.original(meter.averages());
        var second=new short[160];var mask=new byte[20];
        if(gap==160)Session.measure(meter,level,new short[160],true,true);
        int from=gap%160;
        for(int j=0;j<from;j++)mask[j/8]|=1<<(j%8);
        for(int j=from;j<160;j++)second[j]=(short)(9000*Math.exp(-Math.pow((j-from+3)/3.0,2)));
        return gap==160?Session.measure(meter,level,second,true,false):Session.mixed(meter,level,second,mask,true);
    }
    static void negativePeak(){
        // QA f873122c. A negative transient whose peak falls between samples.
        var level=new ReceiveLevel();var meter=new RadioSignal();
        var pre=new short[160];
        for(int j=0;j<160;j++)pre[j]=(short)(1400*Math.cos(j*Math.PI/20));
        for(int j=0;j<15;j++)level.apply(pre);
        var raw=new short[320];
        for(int j=0;j<320;j++)raw[j]=(short)(-29759*Math.exp(-Math.pow((j-156.73849257490483)/2.2045984516626085,2)));
        var a=Arrays.copyOfRange(raw,0,160);var b=Arrays.copyOfRange(raw,160,320);
        var first=Session.measure(meter,level,a,true,false);
        var second=Session.measure(meter,level,b,true,false);
        assert Arrays.equals(raw,0,160,a,0,160)&&Arrays.equals(raw,160,320,b,0,160);
        assert first[159]==-1419&&second[0]==-456:first[159]+" to "+second[0];
        System.out.printf("PASS negative pulse at fractional peak, %d to %d PCM%n",first[159],second[0]);
    }
    // Mobile ReceiveLevelTest.fadingClicks, split at the Windows packet
    // boundary and checked against a single decoder buffer and mixed IAX.
    static void fadingClicks(){
        int worst=0,cases=0;
        for(int sign:new int[]{-1,1})for(int a:new int[]{400,1400,20000}){
            var pre=new short[160];
            for(int j=0;j<160;j++)pre[j]=(short)(a*Math.cos(j*Math.PI/20));
            for(int amp=2000;amp<32000;amp+=1000)for(int width=2;width<=8;width++){
                var pair=new short[320];
                for(int j=0;j<pair.length;j++)pair[j]=(short)(sign*amp*Math.exp(-Math.pow((j-157.0)/width,2)));
                var raw=pair.clone();
                var meter=new RadioSignal();
                var joined=new ReceiveLevel();var split=new ReceiveLevel();var mixed=new ReceiveLevel();
                for(int j=0;j<15;j++){
                    joined.apply(pre);split.apply(pre);mixed.apply(pre);
                }
                var out=Session.measure(meter,joined,pair,true,false);
                assert Arrays.equals(raw,pair);
                for(int at:new int[]{0,160}){
                    var block=Arrays.copyOfRange(raw,at,at+160);
                    var expected=Arrays.copyOfRange(out,at,at+160);
                    assert Arrays.equals(expected,Session.measure(meter,split,block,true,false));
                    assert Arrays.equals(expected,Session.mixed(meter,mixed,block,new byte[20],true));
                    assert Arrays.equals(block,Arrays.copyOfRange(raw,at,at+160));
                }
                worst=Math.max(worst,Math.abs(out[160])-Math.abs(out[159]));
                cases++;
            }
        }
        System.out.printf("Windows falling pulse boundary, %d cases, largest upward step %d PCM%n",cases,worst);
        assert worst<=100:worst;
    }
    // Repeat the wider sweep with fractional peak positions. No buffering
    // or future samples are supplied to the packet currently being played.
    static void pulseSweep(){
        int worst=0,cases=0;
        var meter=new RadioSignal();
        for(int a:new int[]{400,1400,20000}){
            var pre=new short[160];
            for(int j=0;j<160;j++)pre[j]=(short)(a*Math.cos(j*Math.PI/20));
            for(int amp=1000;amp<=31000;amp+=1000)for(int width=1;width<=10;width++)
            for(int shift=0;shift<30;shift++){
                var level=new ReceiveLevel();
                for(int j=0;j<15;j++)level.apply(pre);
                var pair=new short[320];
                double center=159-shift/3.0;
                for(int j=0;j<pair.length;j++)pair[j]=(short)(amp*Math.exp(-Math.pow((j-center)/width,2)));
                var first=Session.measure(meter,level,Arrays.copyOfRange(pair,0,160),true,false);
                var second=Session.measure(meter,level,Arrays.copyOfRange(pair,160,320),true,false);
                worst=Math.max(worst,Math.abs(second[0])-Math.abs(first[159]));
                cases++;
            }
        }
        System.out.printf("Windows pulse sweep, %d cases, largest upward step %d PCM%n",cases,worst);
        assert worst<=100:worst;
    }
    static void verify()throws Exception{
        assert repairedClick(1,0)[0]<repairedClick(-1,0)[0];
        for(int gap:new int[]{1,8,16,80,159,160})
            assert Arrays.equals(repairedClick(1,gap),repairedClick(-1,gap)):gap;
        System.out.println("PASS pulse polarity, raw meter and six packet repair boundaries");
        negativePeak();
        fadingClicks();
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        // This test compares the live leveler to the dry recording. Reflector tests cover the wet path.
        app.p25Noise=false;
        try{
            assert app.leveling&&app.level.isSelected():"New profiles should level received audio";
            app.volume=100;app.playbackGain=0;
            var all=new DoubleSummaryStatistics();
            for(var mode:QuickTune.Mode.values())switch(mode){
                case IAX,NODE,ASL,M17->{check(app,mode,false,all);check(app,mode,true,all);}
                default->check(app,mode,false,all);
            }
            double spread=all.getMax()-all.getMin();
            int paths=QuickTune.Mode.values().length+4;
            assert all.getCount()==8*paths&&spread<3:spread;
            System.out.printf(Locale.ROOT,"PASS %d Windows calls, %d mode and codec combinations, %.2f dB overall spread, live and replay parity%n",all.getCount(),paths,spread);
            System.out.printf("PASS %d single-syllable calls and %d in-stream level changes across all Windows modes%n",8*paths,4*paths);
        }finally{app.dispose();}
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsCallerLevelTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            pulseSweep();
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
            Conduit.profile.removeNode();
            System.exit(0);
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
