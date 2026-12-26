package local.relay.voice;

final class TimerFace {
    static final int REMINDER=60, WARNING=50;
    static final int AMBER=0xffffb65e,RED=0xffbc1832,DARK_RED=0xff76192b;
    static String text(int elapsed,int limit){
        int s=Math.max(0,elapsed);
        if(s>=limit)return "Time limit reached\nRelease PTT";
        if(limit==10)return "Echo test\nAuto stop in "+(limit-s)+"s";
        int remain=REMINDER-s;
        return (remain>0?"Wrap up in "+remain+"s":s==REMINDER?"One minute":"Overtime +"+(-remain)+"s")
            +"\nAuto stop in "+(limit-s)+"s";
    }
    // Align to the elapsed clock even after a late frame or a screen unlock.
    static long nextDelay(long ms,int limit,boolean flashing){
        if(ms>=limit*1000L)return 0;
        long interval=flashing&&ms>=WARNING*1000L&&ms<REMINDER*1000L?500:1000;
        return interval-ms%interval;
    }
    static boolean flash(long ms){return ms>=WARNING*1000L&&ms<REMINDER*1000L&&ms/500%2==0;}
    static int color(long ms,boolean flashing){
        if(ms<WARNING*1000L)return AMBER;
        if(ms>=REMINDER*1000L||!flashing)return RED;
        return flash(ms)?RED:DARK_RED;
    }
    static int preview(int phase,int limit){
        switch(phase){
            case 0:return 49;
            case 1:return 50;
            case 2:return REMINDER;
            case 3:return REMINDER+5;
            default:return limit-1;
        }
    }
}
