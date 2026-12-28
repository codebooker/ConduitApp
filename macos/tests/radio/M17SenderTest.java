package local.relay.voice;

import java.io.IOException;
import java.util.ArrayList;

final class M17SenderTest {
    interface Attempt {void run()throws IOException;}
    static void blocked(Attempt fn){
        try{fn.run();throw new AssertionError();}catch(IOException expected){}
    }
    public static void main(String[] args)throws IOException{
        M17 station=new M17("N0ABC",'D',"M17-M17",'C');
        M17 peer=new M17("K1XYZ",'D',"M17-M17",'C');
        ArrayList<byte[]> frames=new ArrayList<>();
        M17Sender sender=new M17Sender(station,frames::add);
        byte[] quiet=new byte[16];
        blocked(()->sender.voice(quiet,false));
        sender.begin();blocked(sender::begin);
        try(Codec2 mic=new Codec2(true,true);Codec2 speaker=new Codec2(true,false)){
            long power=0;
            int id=0;
            for(int i=0;i<26;i++){
                short[] pcm=new short[640];
                if(i<25)for(int j=0;j<640;j++)pcm[j]=(short)(2500*Math.sin((640*i+j)*.08));
                sender.voice(mic.microphone(pcm),i==25);
                M17.Frame f=peer.parse(frames.get(i),54);
                if(i==0)id=f.stream;
                assert id!=0&&f.stream==id&&f.sequence==i&&f.last==(i==25)&&f.high;
                assert f.caller.equals("N0ABC");
                for(short s:speaker.decode(f.speech))power+=(long)s*s;
            }
            assert power>1000000;
            blocked(()->sender.voice(quiet,true));
            sender.begin();sender.voice(quiet,false);sender.cancel();
            assert peer.parse(frames.get(26),54).stream!=id;
        }
        blocked(()->sender.voice(quiet,true));
        sender.begin();blocked(()->sender.voice(new byte[8],false));
        blocked(()->sender.voice(quiet,false));
        assert frames.size()==27;
        int[] sent={0};
        M17Sender faulty=new M17Sender(station,p->{sent[0]++;throw new IOException();});
        faulty.begin();blocked(()->faulty.voice(quiet,false));blocked(()->faulty.voice(quiet,true));
        assert sent[0]==1;
        M17Sender wrap=new M17Sender(station,p->{
            int n=sent[0]++;
            assert ((p[34]&127)*256+(p[35]&255))==(n&32767);
        });
        sent[0]=0;wrap.begin();
        for(int i=0;i<=32768;i++)wrap.voice(quiet,i==32768);
        System.out.println("PASS synthetic M17 microphone to receiver, tail, sequence rollover, fresh ID and failed stream retirement");
    }
}
