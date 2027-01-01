package local.relay.voice;

import com.formdev.flatlaf.FlatDarkLaf;
import java.io.ByteArrayOutputStream;
import java.nio.*;
import java.util.*;
import javax.swing.SwingUtilities;

/** Change level before encoding, then measure the Mac live and replay output. No devices or network. */
final class MacCallerLevelTest {
    static Master radio(Session s){
        String call="N0ABC";
        return switch(s.mode){
            case BRANDMEISTER->new Master(call,1234567,"127.0.0.1",62031,91,new byte[]{1},s);
            case DSTAR->new Master(call,"REF001",'C',"127.0.0.1",20001,s);
            case YSF->new Master(call,Destination.ysfCode("12345"),s);
            case NXDN->new Master(call,1234,Destination.nxdnCode("65000"),s);
            case P25->new Master(call,1234567,Destination.p25Code("10200"),s);
            case M17->new Master(call,new M17Hosts.Entry(new String[]{"M17-M17","C","127.0.0.1","17000","US","Test"}),'C',s);
            case ECHOLINK->new Master(call,Destination.echoCode("123456"),new byte[0],s);
            case IAX->new Master(call,new IaxNode(Destination.iaxCode("12345"),"127.0.0.1:4569","test","12345","iaxrpt"),new byte[]{1},s);
            case TGIF,FREE,SYSTEM_X,ADN->new Master(call,123456701,"127.0.0.1",62031,s.mode.network.group(91),new byte[]{1},s);
            case NODE,ASL->MacIaxTimingTest.radio(s);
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
    static double turn(Session s,short[] speech,int db,boolean alternate){
        return turn(s,speech,db,alternate,false);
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
            double sum=0,second=0;
            while(pcm.hasRemaining()){
                int sample=pcm.get();
                assert Math.abs(sample)<=7095:sample;
                int pos=pcm.position()-1;
                if(!step)sum+=sample*sample;
                else if(pos%(pcm.capacity()/2)>=3200){
                    if(pos<pcm.capacity()/2)sum+=sample*sample;
                    else second+=sample*sample;
                }
            }
            assert sum>0&&s.drops==0;
            if(step)return Math.abs(10*Math.log10(second/sum));
            return 10*Math.log10(sum/pcm.capacity()/(32768.*32768));
        }finally{s.audio(0,null);}
    }
    static void check(Conduit app,QuickTune.Mode mode,boolean alternate,DoubleSummaryStatistics all){
        var s=new Session(app,true,mode);
        s.link=radio(s);
        try{
            var levels=new DoubleSummaryStatistics();
            for(boolean low:new boolean[]{false,true}){
                var speech=phrase(low);
                for(int db:new int[]{0,-18,-6,-12})levels.accept(turn(s,speech,db,alternate));
            }
            double spread=levels.getMax()-levels.getMin();
            System.out.printf(Locale.ROOT,"%s %s %.2f to %.2f dBFS, %.2f dB spread%n",mode.name(),
                mode==QuickTune.Mode.M17?(alternate?"1600":"3200"):s.link.iax!=null?(alternate?"A-law":"mu-law"):"",
                levels.getMin(),levels.getMax(),spread);
            assert levels.getCount()==8&&spread<3:spread;
            all.combine(levels);
        }finally{s.link.discardUnstarted();}
    }
    static void sweep(Conduit app,boolean lowRate,boolean lighter){
        app.prefs.putBoolean("lighterRx",lighter);
        var s=new Session(app,true,QuickTune.Mode.M17);
        s.link=radio(s);
        var steps=new DoubleSummaryStatistics();
        var brief=new DoubleSummaryStatistics();
        try{
            for(int hz:new int[]{70,76,98,120,132,172,232,250}){
                var noise=new Random(hz);
                short[] raw=new short[38400];
                double phase=0;
                for(int i=0;i<19200;i++){
                    double t=i/16000.,u=t*4.4%1;
                    phase+=2*Math.PI*hz*(1+.07*Math.sin(6*t))/16000;
                    double env=Math.sin(u*Math.PI)*(.72+.26*Math.cos(t*12));
                    double vowel=.5*Math.sin(phase)+.21*Math.sin(phase*3)+.2*Math.sin(phase*6)+.14*Math.sin(phase*10);
                    raw[i]=raw[i+19200]=(short)(15500*env*(u<.11?.13*noise.nextGaussian():vowel));
                }
                short[] opening=Arrays.copyOf(raw,3200);
                var levels=new DoubleSummaryStatistics();
                for(int db=0;db>=-18;db-=3)levels.accept(turn(s,opening,db,lowRate,false));
                double spread=levels.getMax()-levels.getMin();
                brief.accept(spread);
                if(spread>=5.5)System.out.printf(Locale.ROOT,"%d Hz opening %.3f dB%n",hz,spread);
                for(int db:new int[]{-18,18}){
                    double residual=turn(s,raw,db,lowRate,true);
                    steps.accept(residual);
                    if(residual>=2)System.out.printf(Locale.ROOT,"%d Hz %+d dB step residual %.3f dB%n",hz,db,residual);
                }
            }
            assert brief.getMax()<5.5&&steps.getMax()<2:brief+" "+steps;
            System.out.printf(Locale.ROOT,"PASS Mac M17 %s lighter=%s opening %.3f dB, step %.3f dB%n",
                    lowRate?"1600":"3200",lighter,brief.getMax(),steps.getMax());
        }finally{s.link.discardUnstarted();}
    }
    // Same post-loss spectra as the mobile sample parity test.
    static void quietReturn(){
        for(int seed:new int[]{4,5,24,25,35,37,70,74,82}){
            var level=new ReceiveLevel();
            short[] loud=new short[160],soft=new short[160];
            for(int i=0;i<160;i++){
                loud[i]=(short)Math.round(21000*Math.sin(i*Math.PI/10));
                double sum=0;
                for(int k=1;k<=12;k++)sum+=Math.sin(2*Math.PI*i*(70+k*k*seed%430)/8000+k);
                soft[i]=(short)Math.round(260*sum);
            }
            for(int j=0;j<30;j++)level.apply(loud);
            level.concealed(new short[320]);
            short[] out=level.apply(soft);
            double input=0,output=0;
            for(int i=0;i<160;i++){
                input+=soft[i]*soft[i];
                output+=out[i]*out[i];
            }
            double gain=Math.sqrt(output/input);
            double min=input,max=0;
            for(int at=0;at<160;at+=40){
                double power=0;
                for(int i=at;i<at+40;i++)power+=soft[i]*soft[i];
                min=Math.min(min,power);max=Math.max(max,power);
            }
            assert gain>.50&&gain<(max>10*min?.833:.76):seed+" "+gain;
            for(int i=0;i<160;i++)loud[i]=(short)Math.round(31000*Math.sin(i*Math.PI/10));
            for(short sample:level.apply(loud))assert Math.abs(sample)<=7095:sample;
        }
        System.out.println("PASS Mac nine smooth openings after loss and immediate loud returns");
    }
    static void reflectorTiming(Conduit app,int size)throws Exception{
        boolean fusion=size==245;
        var s=app.session=new Session(app,true,fusion?QuickTune.Mode.YSF:QuickTune.Mode.M17,()->0);
        var m=s.link=radio(s);
        try{
            long at=Master.now()-200;
            s.reflectorAudio(new byte[size],0,at-1200);
            assert s.drops==1&&s.queue.isEmpty()&&s.clip.size()==0;
            int delay=fusion?85:55;
            if(fusion){
                var stream=new YsfReceiver.Stream(m.ysf);
                stream.accept(new Ysf.Frame(Ysf.VOICE,2,"K1ABC",new byte[size]),at);
                assert s.queue.isEmpty();
                stream.expire(at+delay);
            }else{
                var stream=new M17Receiver.Stream(m.m17);
                var peer=new M17("K1ABC",'D',"M17-M17",'C');
                byte[] packet=peer.voice(22,1,false,size==16,new byte[size]);
                stream.accept(m.m17.radio.parse(packet,packet.length),at);
                assert s.queue.isEmpty();
                stream.expire(at+delay);
            }
            var b=s.queue.remove();
            assert b.arrival().millis()==at;
            assert s.waitNanos(b,(at+delay)*1_000_000L)==(fusion?35:45)*1_000_000L;
            System.out.println("PASS Mac "+s.mode+" "+size+" byte reorder time and stale replay exclusion");
        }finally{app.session=null;s.end();m.discardUnstarted();}
    }
    static void verify()throws Exception{
        quietReturn();
        FlatDarkLaf.setup();Skin.theme();
        var app=new Conduit();
        // This test compares the live leveler to the dry recording. Reflector tests cover the wet path.
        app.p25Noise=false;
        try{
            app.volume=100;app.playbackGain=0;app.leveling=true;
            MacIaxTimingTest.verify(app);
            for(int size:new int[]{8,16,245})reflectorTiming(app,size);
            var all=new DoubleSummaryStatistics();
            for(var mode:QuickTune.Mode.values())switch(mode){
                case IAX,NODE,ASL,M17->{check(app,mode,false,all);check(app,mode,true,all);}
                case BRANDMEISTER,TGIF,FREE,SYSTEM_X,ADN,DSTAR,YSF,NXDN,P25,ECHOLINK->check(app,mode,false,all);
            }
            for(boolean low:new boolean[]{false,true})
                for(boolean light:new boolean[]{false,true})sweep(app,low,light);
            double spread=all.getMax()-all.getMin();
            assert all.getCount()==144&&spread<3:spread;
            System.out.printf(Locale.ROOT,"PASS 144 Mac calls, 18 configurations, %.2f dB overall spread, live and replay parity%n",spread);
        }finally{
            app.dispose();
            assert !app.desk.clockTimer.isRunning()&&!app.desk.meterTimer.isRunning();
        }
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!MacCallerLevelTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            System.loadLibrary("relay");
            SwingUtilities.invokeAndWait(()->{try{verify();}catch(Exception e){throw new RuntimeException(e);}});
            Conduit.profile.removeNode();
            System.exit(0);
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
