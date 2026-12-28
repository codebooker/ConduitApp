package local.relay.voice;

public final class TaperedVowelTest {
    // Fixed synthetic M17 1600 low vowel, phrase(true) at sample 46720,
    // normalized to 400 RMS. Decoder rounding varies between host and ARM.
    // A 3 ms fade used to trigger a spurious 127-sample pitch match.
    static short[] samples(){
        short[] vowel={
            -348,-452,-532,-578,-585,-553,-492,-419,-353,-303,-265,-228,-176,-107,-31,40,
            96,135,165,192,219,241,251,245,224,192,159,128,101,77,52,24,
            0,-19,-31,-37,-40,-44,-45,-41,-30,-14,3,20,34,44,54,63,
            71,77,75,62,40,19,6,6,14,19,17,4,-16,-34,-48,-64,
            -85,-115,-151,-182,-204,-216,-221,-229,-243,-261,-278,-284,-277,-268,-267,-278,
            -294,-285,-208,-25,273,659,1063,1381,1525,1513,1355,1055,697,347,33,-240,
            -475,-675,-834,-943,-990,-968,-890,-780,-665,-568,-492,-425,-351,-256,-142,-22,
            87,175,240,293,340,381,409,414,398,364,319,264,207,152,107,70,
            36,2,-29,-54,-72,-80,-78,-67,-52,-35,-17,3,26,54,83,104,
            117,120,115,104,87,69,47,28,16,11,10,5,-11,-39,-76,-111,
            -150,-181,-212,-249,-286,-313,-326,-329,-332,-341,-354,-367,-369,-363,-355,-354,
            -370,-381,-343,-205,76,491,976,1413,1641,1695,1624,1398,1018,608,237,-78,
            -345,-574,-765,-907,-985,-990,-930,-826,-709,-601,-515,-441,-366,-278,-174,-63,
            41,128,198,257,307,344,359,347,315,271,224,178,135,97,66,41,
            21,3,-13,-25,-32,-35,-37,-38,-38,-34,-25,-13,-1,10,15,21,
            29,37,44,44,36,24,15,12,12,12,7,-2,-14,-24,-29,-34,
            -40,-51,-65,-80,-91,-94,-92,-88,-89,-96,-104,-109,-109,-103,-98,-98,
            -106,-117,-119,-95,-31,75,212,356,478,549,555,498,393,266,140,30,
            -61,-135,-195,-244,-278,-293,-288,-267,-236,-202,-169,-140,-114,-90,-65,-38,
            -10,18,44,66,82,92,95,93,88,80,70,58,45,34,25,19,
        };
        short[] faded=vowel.clone();
        for(int i=0;i<24;i++)faded[i]=(short)(faded[i]*i/24);
        short[] input=new short[6*vowel.length];
        for(int i=0;i<6;i++)System.arraycopy(i==5?faded:vowel,0,input,i*vowel.length,vowel.length);
        return input;
    }
    static double rms(short[] block){
        double sum=0;
        for(short x:block)sum+=(double)x*x;
        return Math.sqrt(sum/block.length);
    }
    static void check(){
        short[] input=samples();
        short[] vowel=java.util.Arrays.copyOf(input,320);
        short[] faded=java.util.Arrays.copyOfRange(input,1600,1920);
        for(boolean high:new boolean[]{false,true})for(boolean light:new boolean[]{false,true}){
            ReceiveLevel level=new ReceiveLevel(light,high);
            for(int i=0;i<5;i++)level.apply(vowel,15);
            double boost=20*Math.log10(rms(level.apply(faded,15))/rms(faded));
            String label="M17 "+(high?3200:1600)+(light?" lighter":" normal");
            System.out.println(label+" taper gain "+boost+" dB");
            assert Math.abs(boost)<1:label+" false pitch at taper "+boost;
        }
        System.out.println("PASS both M17 rates and filters without false taper gain");
    }
    public static void main(String[] args)throws java.io.IOException{
        if(args.length==1&&args[0].equals("pcm")){
            var buffer=java.nio.ByteBuffer.allocate(1920*2).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            buffer.asShortBuffer().put(samples());
            System.out.write(buffer.array());
        }else check();
    }
}
