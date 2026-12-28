package local.relay.voice;

public class EchoPlayoutTest {
    static EchoVoice packet(int seq){
        byte[] data=new byte[132];
        for(int i=0;i<132;i+=33)data[i]=(byte)208;
        return EchoVoice.parse(EchoVoice.packet(seq,data),144);
    }
    static int sweep(int base,int[] order,int size,int mask){
        StringBuilder got=new StringBuilder(),expected=new StringBuilder();
        EchoPlayout queue=new EchoPlayout(new EchoPlayout.Sink(){
            int previous=-1;
            public void voice(EchoVoice v,int missing){
                assert missing==(previous<0?0:(v.sequence-previous-1)&65535);
                previous=v.sequence;
                if(missing>0)got.append("- ");
                got.append(v.sequence).append(" ");
            }
        });
        assert queue.accept(packet(base),0);
        for(int i=0;i<size;i++){
            EchoVoice frame=packet((base+order[i])&65535);
            assert queue.accept(frame,100+i*10);
            assert !queue.accept(frame,105+i*10);
        }
        queue.drain(210);
        assert queue.deadline()==Long.MAX_VALUE;
        int last=0;
        expected.append(base).append(" ");
        for(int n=1;n<=4;n++)if((mask&(1<<n))!=0){
            if(n>last+1)expected.append("- ");
            expected.append((base+n)&65535).append(" ");
            last=n;
        }
        assert got.toString().contentEquals(expected):got+" vs "+expected;
        int cases=1;
        for(int n=1;n<=4;n++)if((mask&(1<<n))==0){
            order[size]=n;
            cases+=sweep(base,order,size+1,mask|(1<<n));
        }
        return cases;
    }
    static void dueBatches(){
        int cases=0;
        for(int base:new int[]{0,65532,65533,65534,65535}){
            EchoVoice[] frames=new EchoVoice[6];
            for(int i=0;i<frames.length;i++)frames[i]=packet((base+i)&65535);
            for(int order=0;order<2401;order++){
                int[] previous={-1},seen={0};
                EchoPlayout q=new EchoPlayout((frame,lost)->{
                    int n=(frame.sequence-base)&65535;
                    assert n<=4&&n>previous[0]&&lost==n-previous[0]-1;
                    previous[0]=n;
                    seen[0]|=1<<n;
                });
                q.accept(frames[0],0);
                q.accept(frames[4],100);
                EchoVoice[] batch=new EchoVoice[4];
                int expected=17,value=order;
                for(int i=0;i<4;i++,value/=7){
                    int index=value%7;
                    if(index<6)batch[i]=frames[index];
                    if(index<5)expected|=1<<index;
                }
                assert q.repairDue(batch,180)==(expected!=17);
                assert seen[0]==expected&&q.deadline()==Long.MAX_VALUE;
                cases++;
            }
        }
        assert cases==12005;
        System.out.println("PASS EchoLink "+cases+" deadline batches across wrap, partial loss, duplicates and invalid packets");
    }
    static void openings(){
        java.util.List<Integer> got=new java.util.ArrayList<>();
        EchoPlayout q=new EchoPlayout((frame,lost)->{assert lost==0;got.add(frame.sequence);});
        for(int seq=0;seq<65536;seq++){
            int previous=(seq-1)&65535;
            EchoVoice second=packet(seq);
            assert q.accept(second,100,true)&&got.isEmpty()&&q.deadline()==140;
            assert !q.accept(second,110,true)&&!q.accept(packet((seq-2)&65535),120,true);
            assert q.accept(packet(previous),139,true);
            assert got.size()==2&&got.get(0)==previous&&got.get(1)==seq;
            assert !q.accept(second,141,true)&&q.deadline()==Long.MAX_VALUE;
            q.reset();got.clear();
        }
        q.accept(packet(0),0,true);q.drain(39);assert got.isEmpty();
        assert !q.accept(packet(65535),40,true)&&got.size()==1;
        q.reset();q.accept(packet(1),50,true);q.reset();q.drain(110);
        assert got.size()==1&&q.deadline()==Long.MAX_VALUE;
        q.accept(packet(2),120,true);q.end();assert got.size()==2&&got.get(1)==2;
        q.accept(packet(3),130,false);assert got.size()==3;
        q.end();q.accept(packet(4),200,true);
        assert got.size()==4&&q.deadline()==Long.MAX_VALUE&&!q.accept(packet(3),201,true);
        q.end();q.accept(packet(6),210,true);assert got.size()==4;
        q.accept(packet(5),215,true);
        assert got.size()==6&&got.get(4)==5&&got.get(5)==6;
        q.reset();q.accept(packet(9),300,true);q.accept(packet(10),310,true);
        assert got.size()==8&&got.get(6)==9&&got.get(7)==10;
        System.out.println("PASS EchoLink all 65536 reversed opening pairs, deadline, cancellation, end and immediate proxy");
    }
    public static void main(String[] args){
        dueBatches();openings();
        for(int seq=0;seq<65536;seq++){
            int first=seq;
            int[] delivered={0};
            EchoPlayout q=new EchoPlayout((frame,lost)->{
                assert lost==0&&frame.sequence==((first+delivered[0])&65535);
                delivered[0]++;
            });
            q.accept(packet(seq),0);
            q.accept(packet((seq+2)&65535),160);
            q.accept(packet((seq+3)&65535),170);
            assert !q.repairGap(null,240)&&!q.repairGap(packet(seq),240);
            assert !q.repairGap(packet((seq+2)&65535),240)&&q.deadline()==240;
            assert q.repairGap(packet((seq+1)&65535),240);
            assert delivered[0]==4&&q.deadline()==Long.MAX_VALUE;
        }
        System.out.println("PASS EchoLink deadline repair and pending drain at all 65536 sequence positions");
        int cases=0;
        for(int n=0;n<256;n++)cases+=sweep((65408+n)&65535,new int[4],0,0);
        assert cases==16640;
        System.out.println("PASS EchoLink "+cases+" four-packet arrival and loss orders with duplicates around wrap");
        StringBuilder got=new StringBuilder();
        EchoPlayout queue=new EchoPlayout(new EchoPlayout.Sink(){
            public void voice(EchoVoice v,int missing){
                if(missing>0)got.append("- ");
                got.append(v.sequence).append(" ");
            }
        });
        assert queue.accept(packet(10),0);
        assert queue.accept(packet(13),240);
        assert queue.accept(packet(11),242);
        assert queue.accept(packet(12),244);
        assert got.toString().equals("10 11 12 13 "):got;
        queue.reset();got.setLength(0);
        queue.accept(packet(65534),0);
        queue.accept(packet(0),80);
        queue.accept(packet(0),100);
        queue.accept(packet(65535),148);
        queue.accept(packet(65535),158);
        queue.accept(packet(2),240);
        queue.drain(319);
        assert got.toString().equals("65534 65535 0 ");
        queue.drain(320);
        queue.accept(packet(1),327);
        queue.accept(packet(4),360);
        queue.accept(packet(5),390);
        queue.accept(packet(2800),450);
        queue.end();
        queue.accept(packet(1),900);
        queue.accept(packet(3),980);
        queue.end();
        assert got.toString().equals("65534 65535 0 - 2 - 4 5 - 2800 1 - 3 "):got;
        got.setLength(0);
        queue.accept(packet(65534),0);
        queue.accept(packet(2),100);
        queue.accept(packet(0),110);
        assert !queue.accept(packet(2),150)&&queue.deadline()==180;
        queue.drain(179);assert got.toString().equals("65534 ");
        queue.drain(180);assert got.toString().equals("65534 - 0 - 2 "):got;
        assert !queue.accept(packet(1),181)&&queue.deadline()==Long.MAX_VALUE;
        queue.accept(packet(4),200);queue.accept(packet(6),240);
        queue.drain(280);assert queue.deadline()==320;
        queue.accept(packet(5),290);
        assert got.toString().endsWith("2 - 4 5 6 "):got;
        queue.accept(packet(9),300);queue.reset();queue.drain(400);
        assert got.toString().endsWith("2 - 4 5 6 ")&&queue.deadline()==Long.MAX_VALUE;
        got.setLength(0);
        for(int n:new int[]{0,4,3,2,5,6})assert queue.accept(packet(n),1000);
        assert got.toString().equals("0 - 2 3 4 5 6 "):got;
        assert !queue.accept(packet(1),1001);
        assert queue.deadline()==Long.MAX_VALUE;
        System.out.println("PASS EchoLink two delayed arrivals, wrap, independent deadlines, duplicate tail and cancellation");
        System.out.println("PASS EchoLink reversed packets, wrap, duplicate suppression, bounded gaps and burst reset");
    }
}
