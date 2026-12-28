package local.relay.voice;

final class RadioSignalTest {
    static void replacementStats(){
        Incoming.Call call=new Incoming.Call(1);
        Incoming.Playback live=new Incoming.Playback(call,false);
        live.sampleUnderruns(0,()->2);
        live.sampleUnderruns(0,()->3);
        live.sampleUnderruns(0,()->{throw new IllegalStateException();});
        int previous=live.underruns;
        assert previous==3&&call.signal.underruns==3;
        for(int count:new int[]{0,1,1,3,-1,0})live.sampleUnderruns(previous,()->count);
        assert live.underruns==6&&call.signal.underruns==6;
        new Incoming.Playback(call,true).sampleUnderruns(0,()->{throw new AssertionError();});
        assert call.signal.underruns==6;
        live.sampleUnderruns(previous,()->Integer.MAX_VALUE);
        assert call.signal.underruns==Integer.MAX_VALUE;
        System.out.println("PASS underruns survive track replacement, failed reads and replay");
    }
    static void voicedGap(){
        int peakError=0;
        for(int period=20;period<=100;period++)for(int shift=0;shift<8;shift++){
            short[] prior=new short[160],gap=new short[320];
            for(int i=0;i<160;i++){
                double x=(i+shift)*2*Math.PI/period;
                prior[i]=(short)Math.round(8000*Math.sin(x)+2600*Math.sin(3*x)+1400*Math.sin(6*x));
            }
            assert Incoming.Playback.extendPitch(prior,gap);
            assert gap[0]==prior[159]&&gap[319]==0;
            for(int i=4;i<319;i++){
                int expected=prior[160-period+i%period]*Math.min(240,319-i)/240;
                peakError=Math.max(peakError,Math.abs(expected-gap[i]));
            }
        }
        System.out.println("648 periodic packet repairs, max deviation after first four samples "+peakError);
        assert peakError==0;
    }
    static void fractionalGap(){
        long error=0,energy=0;
        int cases=0;
        for(int hz=82;hz<=384;hz++)for(int phase=0;phase<8;phase++){
            short[] wave=new short[480],gap=new short[320];
            for(int i=0;i<wave.length;i++){
                double x=(i*hz/8000.+phase/8.)*2*Math.PI;
                wave[i]=(short)Math.round(8000*Math.sin(x)+2600*Math.sin(3*x)+1400*Math.sin(6*x));
            }
            assert Incoming.Playback.extendPitch(java.util.Arrays.copyOf(wave,160),gap);
            assert gap[0]==wave[159]&&gap[319]==0;
            for(int i=4;i<319;i++){
                int expected=wave[160+i]*Math.min(240,319-i)/240;
                int delta=expected-gap[i];
                error+=(long)delta*delta;
                energy+=(long)expected*expected;
            }
            cases++;
        }
        System.out.println("Periodic gaps "+cases+" relative squared error "+(double)error/energy);
        assert error*100<energy;
    }
    static void transientLoss(){
        for(Incoming.Timing timing:Incoming.Timing.values()){
            if(timing==Incoming.Timing.IAX)continue; // Timestamp repairs have a separate path.
            Incoming.Call c=new Incoming.Call(1);
            switch(timing){
                case P25:c.p25=true;break;
                case STAR:c.station="TEST";break;
                case M17:c.m17=c.high=true;break;
                case FUSION:c.ysf=true;break;
                case NXDN:c.nxdn=true;break;
                case ECHO:c.iax=c.echoLink=true;break;
                case DMR:break;
                default:throw new AssertionError();
            }
            assert c.timing()==timing;
            int size=timing.ms*8;
            for(boolean replay:new boolean[]{false,true})for(int pos=0;pos<160;pos++){
                Incoming.Playback p=new Incoming.Playback(c,replay);
                short[] raw=new short[size];
                raw[size-160+pos]=Short.MIN_VALUE;
                short last=raw[size-1];
                p.smooth(raw);
                short[] gap=p.smooth(null);
                assert gap.length==size&&gap[0]==last;
                for(int i=1;i<size;i++){
                    assert Math.abs((int)gap[i])<=Math.abs((int)gap[i-1]);
                    assert i<23||gap[i]==0;
                }
                assert java.util.Arrays.equals(p.smooth(null),new short[size]);
            }
        }
        System.out.println("PASS live and replay impulse isolation across seven packet timings");
    }
    static void gaps(){
        for(boolean m17:new boolean[]{true,false})for(boolean leveling:new boolean[]{false,true}){
            Incoming.Call c=new Incoming.Call(1);
            c.p25=!m17;c.m17=m17;c.high=true;
            Incoming.Playback p=new Incoming.Playback(c,false);
            if(leveling)p.level=new ReceiveLevel();
            int size=m17?320:160;
            short[] first=new short[size];
            java.util.Arrays.fill(first,Short.MAX_VALUE);
            p.stage(first);p.accepted(size);
            assert c.signal.fullScale==size;
            p.stage(m17?p.m17Frame(new byte[0]):p.p25Frame(new byte[0]));
            assert p.pending.length==size&&p.pending[0]!=0;
            p.accepted(1);p.accepted(size-1);
            assert c.signal.fullScale==size:"concealment counted as clipping "+c.signal.fullScale;
            short[] next=new short[size];
            next[0]=Short.MIN_VALUE;next[23]=Short.MAX_VALUE;
            p.stage(next);
            assert p.pending[0]==0&&c.signal.fullScale==size;
            p.accepted(1);
            assert c.signal.highest==32768&&c.signal.fullScale==size+1:"fade hid decoded peak";
            p.reopened=true;p.accepted(22);
            assert c.signal.fullScale==size+1;
            p.accepted(size-23);
            assert c.signal.fullScale==size+2;
        }
        System.out.println("PASS P25 and M17 meter ignores concealment and counts raw recovery peaks once across partial writes");
    }
    static void inputPeak(){
        for(boolean leveling:new boolean[]{false,true})for(boolean phone:new boolean[]{false,true})
            for(int boost=0;boost<Speaker.DB.length;boost++){
                Incoming.Call c=new Incoming.Call(1);
                Incoming.Playback cursor=new Incoming.Playback(c,false);
                if(leveling)cursor.level=new ReceiveLevel();
                short[] raw=new short[160];
                for(int i=0;i<raw.length;i++)raw[i]=(short)(i%2==0?8192:-8192);
                cursor.stage(raw);
                short[] speaker=Speaker.voice(cursor.pending,phone,boost);
                if(!leveling&&phone&&boost==Speaker.DEFAULT)assert Math.abs((int)speaker[0])>20000;
                assert c.signal.highest==0;
                cursor.accepted(71);
                assert c.signal.highest==8192&&RadioSignal.db(c.signal.highest)==-12;
                assert c.signal.averages()==0;
                cursor.reopened=true;cursor.accepted(89);
                assert RadioSignal.original(c.signal.averages())==8192;
                if(!leveling)assert RadioSignal.leveled(c.signal.averages())==8192;
                assert c.signal.fullScale==0&&c.signal.highest==8192;
                cursor.stage(new short[]{-15000,Short.MAX_VALUE,Short.MIN_VALUE,0});
                cursor.accepted(1);
                assert c.signal.highest==15000&&c.signal.fullScale==0;
                cursor.accepted(1);
                assert c.signal.highest==32767&&c.signal.fullScale==1;
                cursor.accepted(2);
                assert c.signal.highest==32768&&c.signal.fullScale==2;
                Incoming.Playback replay=new Incoming.Playback(c,true);
                replay.stage(new short[]{Short.MIN_VALUE});replay.accepted(1);
                assert c.signal.fullScale==2;
            }
        assert RadioSignal.display(31999).equals("<0 dBFS");
        assert RadioSignal.display(32767).equals("0 dBFS");
        System.out.println("PASS decoded RX peak invariant across boost, leveling, device, partial writes, route retry and replay");
    }
    static void continuous(){
        for(int step:new int[]{1,5,10,20,40,60,80,100,120}){
            RadioSignal s=new RadioSignal(),reference=new RadioSignal();
            long start=123456000000L;
            s.publish(32768,start);reference.publish(32768,start);
            for(int ms=step;ms<=1800;ms+=step){
                long now=start+ms*1000000L;
                s.publish(0,now);
                assert s.level(now)==reference.level(now):"silence held peak at "+ms+" ms for "+step+" ms writes";
            }
            assert s.highest==32768&&s.level(start+1800000000L)==0;
            long speech=start+2000000000L;
            s.publish(32000,speech);
            for(int ms=step;ms<=1200;ms+=step)s.publish(2048,speech+ms*1000000L);
            assert s.level(speech+1200000000L)==2048:"quiet voice stuck at old peak";
            s.publish(16000,speech+1210000000L);
            assert s.level(speech+1210000000L)==16000:"slow attack";
            s.publish(16000,speech+1290000000L);
            assert s.level(speech+1375000000L)==16000:"sustained tone dropped";
            assert s.level(speech+1380000000L)<16000&&s.highest==32768;
        }
        System.out.println("PASS live meter decays through continuous quiet samples at nine write intervals and retains the call maximum");
    }
    static void averages(){
        RadioSignal s=new RadioSignal();
        short[] x=new short[640],y=new short[640];
        java.util.Arrays.fill(x,160,320,(short)103);
        java.util.Arrays.fill(y,0,320,Short.MAX_VALUE);
        java.util.Arrays.fill(x,320,480,(short)8192);
        java.util.Arrays.fill(y,320,480,(short)-4096);
        java.util.Arrays.fill(x,480,640,Short.MIN_VALUE);
        java.util.Arrays.fill(y,480,640,(short)4096);
        s.receivedAudio(x,y,0,479);
        assert s.averages()==0;
        s.receivedAudio(x,y,479,1);
        long first=s.averages();
        assert RadioSignal.original(first)==8192&&RadioSignal.leveled(first)==4096;
        for(int i=480;i<640;i++)s.receivedAudio(x,y,i,1);
        assert RadioSignal.original(s.averages())==Math.round(Math.sqrt((8192.0*8192+32768.0*32768)/2));
        assert RadioSignal.leveled(s.averages())==4096&&s.fullScale==160;
        System.out.println("PASS paired pre-boost RX RMS across silence, noise gate, single-sample writes and full scale");
    }
    static void finalBlock(){
        RadioSignal signal=new RadioSignal();
        short[] raw=new short[240],out=new short[240];
        java.util.Arrays.fill(raw,0,160,(short)1200);
        java.util.Arrays.fill(raw,160,240,(short)2400);
        java.util.Arrays.fill(out,(short)1800);
        signal.receivedAudio(raw,out,0,240);
        assert RadioSignal.original(signal.averages())==1200;
        signal.finishAudio();
        long pair=signal.averages();
        assert RadioSignal.original(pair)==1697&&RadioSignal.leveled(pair)==1800;
        signal.finishAudio();
        signal.receivedAudio(new short[]{103},out,0,1);
        signal.finishAudio();
        assert signal.averages()==pair;
        System.out.println("PASS weighted short final block and silence gate");
    }
    public static void main(String[] args){
        finalBlock();
        replacementStats();voicedGap();fractionalGap();transientLoss();
        averages();
        continuous();
        inputPeak();
        gaps();
        RadioSignal s=new RadioSignal();
        assert RadioSignal.loss(s.snapshot()).equals("—");
        s.sample(new short[]{32767,-16384,0},1,2);
        assert RadioSignal.db(s.highest)==-6;
        s.sample(new short[]{Short.MIN_VALUE},0,1);
        assert s.highest==32768&&RadioSignal.db(s.highest)==0;
        long now=System.nanoTime();
        s.publish(32768,now);
        assert s.level(now+50000000)==32768&&s.level(now+1500000000)==0;
        s.accept(false,false,0);
        assert RadioSignal.loss(s.snapshot()).equals("0%");
        for(int i=0;i<3;i++)s.accept(false,true,0);
        s.accept(false,false,6);
        assert RadioSignal.loss(s.snapshot()).equals("75%");
        RadioSignal p=new RadioSignal();
        p.accept(true,false,0);p.accept(true,true,0);p.accept(true,false,0);
        assert RadioSignal.loss(p.snapshot()).equals("33.3%");
        for(int i=0;i<3000;i++)p.accept(true,false,0);
        assert RadioSignal.loss(p.snapshot()).equals("<0.1%");
        for(int mask:new int[]{-1,255}){
            RadioSignal rx=new RadioSignal();
            DmrOrder[] lane=new DmrOrder[1];
            DmrOrder d=lane[0]=new DmrOrder(mask,(bytes,t)->{
                if(bytes!=null)rx.accept(false,false,lane[0].skipped);
            });
            d.start(254);
            d.offer(256&mask,new byte[27],0);
            d.offer(255,new byte[27],1);
            d.offer(256&mask,new byte[27],2);
            assert RadioSignal.received(rx.snapshot())==2&&RadioSignal.missing(rx.snapshot())==0;
            d.offer(258&mask,new byte[27],3);
            d.expire(1000);
            d.offer(259&mask,new byte[27],1001);
            assert RadioSignal.received(rx.snapshot())==4&&RadioSignal.missing(rx.snapshot())==1;
        }
        System.out.println("PASS RX/TX peak hold, full scale, P25 frames, uncapped reflector gaps, DMR reorder, duplicate, wrap and loss");
    }
}
