package local.relay.voice;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Synthetic voice, memory output only. No hardware, socket, service or account. */
final class M17TransmitTest {
    static void rejected(String row){
        try{new M17Hosts(new ByteArrayInputStream(row.getBytes(StandardCharsets.UTF_8)));throw new AssertionError();}
        catch(IOException expected){}
    }
    static M17Hosts.Entry directory(Path file)throws Exception{
        var hosts=new M17Hosts(Files.newInputStream(file));
        int modules=0;
        for(var row:hosts.entries.values()){
            for(char m:row.modules.toCharArray()){
                assert hosts.lookup(row.ref,m)==row;
                M17 target=new M17("N0ABC",'D',row.ref,m);
                assert M17.label(target.destination).equals(row.ref+" "+m);
                modules++;
            }
        }
        assert modules==1702&&hosts.entries.size()==170;
        String row="M17-ABC\tAC\tserver.example\t17002\tUS\tTest";
        rejected(row+"\n"+row);rejected(row.replace("AC","CA"));rejected(row.replace("AC","AA"));
        rejected(row.replace("server.example","127.0.0.1"));rejected(row.replace("17002","65536"));
        rejected(row.replace("server.example","10.0.0.1"));
        try{hosts.lookup("M17-002",'Z');throw new AssertionError();}catch(IOException expected){}
        System.out.println("PASS M17 offline directory, 170 classic reflectors, 1702 modules, duplicates and invalid endpoints");
        return hosts.lookup("M17-M17",'C');
    }
    static final int module=Destination.m17Code("M17-M17 C");
    static Master client(M17Hosts.Entry entry,boolean locked,M17Sender.Output output){
        Master m=new Master("N0ABC",entry,'C',new Master.Listener(){
            public boolean listenOnly(){return locked;}
            public void online(){}
            public void audio(int source,byte[] speech){}
            public void failed(String message){throw new AssertionError(message);}
        });
        assert !m.unlockGroup(module,60,true);
        m.m17.attach(output);m.m17.linked();
        assert m.tg==module&&!m.unlockGroup('C',60,true);
        assert !m.unlockGroup(Destination.m17Code("M17-002 C"),60,true);
        assert !m.unlockGroup(Destination.m17Code("M17-M17 B"),60,true);
        return m;
    }
    static Press press(Master m){
        assert m.unlockGroup(module,60,true)&&m.reserve();
        return new Press(m,()->true,60);
    }
    static void finish(Master m)throws IOException{
        m.endCall();m.releaseGroup();assert !m.enabled()&&!m.reserve();
    }
    public static void main(String[] args)throws Exception{
        M17Hosts.Entry entry=directory(Path.of(args.length==0?"assets/m17.tsv":args[0]));
        List<byte[]> frames=new ArrayList<>();
        Master listen=client(entry,true,frames::add);
        assert !listen.unlockGroup(module,60,true)&&!listen.reserve();
        M17SenderTest.blocked(listen::startGroup);
        Master m=client(entry,false,frames::add);
        assert !m.tune(91)&&!m.tune(Destination.m17Code("M17-M17 B"));
        assert m.unlockGroup(module,60,true);
        m.lastAck=Master.now()-12000;
        assert !m.reserve();m.m17.heartbeat();assert m.reserve();
        assert !new Press(m,()->false,60).put(new byte[16]);
        finish(m);
        Press interrupted=press(m);
        m.traffic(false);m.occupiedUntil=0;
        M17SenderTest.blocked(()->interrupted.put(new byte[16]));
        finish(m);
        assert frames.isEmpty();
        M17 peer=new M17("K1XYZ",'D',"M17-M17",'C');
        int prior=0;
        for(int repeat=0;repeat<3;repeat++){
            Press gate=press(m);assert gate.limit==1499;
            try(Codec2 mic=new Codec2(true,true);Codec2 decoder=new Codec2(true,false)){
                short[] pcm=new short[640];
                long energy=0;
                for(int i=0;i<25;i++){
                    for(int j=0;j<640;j++)pcm[j]=(short)(5000*Math.sin(.1*(i*640+j)));
                    assert gate.put(mic.microphone(pcm));
                }
                m.writeTail(mic.microphone(new short[640]));
                M17SenderTest.blocked(()->m.writeVoice(new byte[16]));
                finish(m);assert frames.size()==26;
                int id=0;
                for(int i=0;i<26;i++){
                    M17.Frame frame=peer.parse(frames.get(i),54);
                    if(i==0)id=frame.stream;
                    assert frame.stream==id&&id!=prior&&frame.sequence==i&&frame.last==(i==25);
                    assert frame.high&&frame.caller.equals(m.call);
                    for(short v:decoder.decode(frame.speech))energy+=(long)v*v;
                }
                assert energy>1000000;prior=id;frames.clear();
            }
        }
        for(int reason=0;reason<6;reason++){
            Master test=client(entry,false,frames::add);
            Press gate=press(test);assert gate.put(new byte[16]);
            switch(reason){
                case 0:test.disconnect();break;
                case 1:test.lockGroup();break;
                case 2:test.m17.offline();break;
                case 3:test.lastAck=Master.now()-12000;break;
                case 4:test.traffic(false);break;
                case 5:test.connected=false;break;
            }
            M17SenderTest.blocked(()->gate.put(new byte[16]));
            M17SenderTest.blocked(()->test.writeTail(new byte[16]));
            finish(test);assert frames.size()==1;frames.clear();
        }
        Master failure=client(entry,false,p->{throw new IOException("fixture");});
        Press gate=press(failure);
        M17SenderTest.blocked(()->gate.put(new byte[16]));
        finish(failure);
        System.out.println("PASS in-memory M17 PTT, 3 speech streams, module identity, listen only, late traffic, heartbeat, cancellation and output failure");
    }
}
