package local.relay.voice;

import android.content.Context;

/** Stable storage keys independent of display labels and network names. */
enum TxGain {
    P25("P25"), NXDN("NXDN"), DMR("DMR"), DSTAR("D-STAR"), M17("M17"), FUSION("System Fusion"),
    ALLSTAR("AllStarLink"), IAX("IAX Direct"), ECHO("EchoLink");
    final String title;
    TxGain(String title){this.title=title;}
    static TxGain live(Master link){
        if(link.el!=null)return ECHO;
        if(link.iax!=null)return Destination.iax(link.tg)?IAX:ALLSTAR;
        if(link.nxdn!=null)return NXDN;
        if(link.p25!=null)return P25;
        if(link.ysf!=null)return FUSION;
        if(link.m17!=null)return M17;
        return link.star!=null?DSTAR:DMR;
    }
    static TxGain preview(int choice){
        switch(choice){
            case 2:return DSTAR;
            case 3:return DMR;
            case 4:case 5:return M17;
            case 6:return FUSION;
            case 7:return P25;
            case 8:return IAX;
            case 9:return ECHO;
            case 10:return ALLSTAR;
            case 11:return NXDN;
            default:throw new IllegalArgumentException();
        }
    }
    String key(){return "txGainDb."+name();}
    static boolean valid(int db){return db>=-24&&db<=6&&db%3==0;}
    int read(Context app){
        int db=app.getSharedPreferences("audio",0).getInt(key(),-12);
        return valid(db)?db:-12;
    }
    void save(Context app,int db){
        if(!valid(db))throw new IllegalArgumentException();
        app.getSharedPreferences("audio",0).edit().putInt(key(),db).apply();
    }
    static String label(int db){return (db>0?"+":"")+db+" dB";}
}
