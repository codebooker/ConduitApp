package local.relay.voice;

public class SpeechEQTest {
    public static void main(String[] args){
        int old=0x132c;
        for(int band=0;band<3;band++){
            assert SpeechEQ.index(old,band)==SpeechEQ.DEFAULT[band];
            for(int n=0;n<=SpeechEQ.LAST[band];n++){
                int p=SpeechEQ.withIndex(old,band,n);
                assert SpeechEQ.index(p,band)==n;
                assert (p&8191)==old;
                assert SpeechEQ.withIndex(p,band,SpeechEQ.DEFAULT[band])==old;
                for(int j=0;j<3;j++)if(j!=band)assert SpeechEQ.index(p,j)==SpeechEQ.DEFAULT[j];
            }
        }
        assert (old&SpeechEQ.SETTINGS)==0x32c;
        System.out.println("PASS EQ centers, gain and protection flags");
    }
}
