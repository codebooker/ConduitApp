package local.relay.voice;

import android.app.Dialog;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.view.*;
import android.widget.*;

/** Read-only home display. Never poll the socket, open a mic, or wake an idle screen. */
final class RadioMeter extends ScheduledView {
    final Main m;
    final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    final float unit;
    private Geometry layout;
    // Compute once per measurement. A new reading must never move the bars,
    // change the view height or push the controls below it away from a finger.
    static final class Geometry {
        final float type,baseline,left,step,barTop,barBottom,firstY,secondY,gap;
        final int height;
        Geometry(Paint p,int width,float density,float sp13){
            gap=6*density;
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(sp13);
            while(p.getTextSize()>1&&p.measureText("LAST")+gap+p.measureText("-90 dBFS")>width)
                p.setTextSize(p.getTextSize()*.96f);
            type=p.getTextSize();
            float start=Math.max(40*density,p.measureText("LAST")+gap);
            float end=Math.max(72*density,p.measureText("-90 dBFS")+gap);
            boolean separate=width-start-end<96*density;
            left=separate?0:start;
            step=(separate?width:width-start-end)/24;
            float line=Math.max(22*density,p.descent()-p.ascent()+4*density);
            baseline=(line-p.ascent()-p.descent())/2;
            barTop=separate?line+2*density:(line-11*density)/2;
            barBottom=barTop+11*density;
            p.setTypeface(Typeface.DEFAULT);
            boolean stack=p.measureText("Packet loss   99.9%")+gap+p.measureText("Underruns   999   ›")>width;
            float offset=separate?barBottom+2*density:line;
            firstY=offset+baseline;
            secondY=firstY+(stack?line:0);
            height=(int)Math.ceil(Math.max(48*density,offset+(stack?2:1)*line+2*density));
        }
        private String lastFirst,lastSecond;
        private float lastSize;
        float statSize(Paint p,int width,String first,String second){
            if(first.equals(lastFirst)&&second.equals(lastSecond))return lastSize;
            p.setTextSize(type);
            // Android can round glyph advances independently. Check the actual
            // resized strings again rather than assuming a linear width.
            while(p.getTextSize()>1){
                float a=p.measureText(first),b=p.measureText(second);
                float needed=firstY==secondY?a+b+gap:Math.max(a,b);
                if(needed<=width)break;
                p.setTextSize(p.getTextSize()*Math.min(.96f,width/needed));
            }
            lastFirst=first;
            lastSecond=second;
            return lastSize=p.getTextSize();
        }
    }
    @Override protected void onMeasure(int widthSpec,int heightSpec){
        int width=MeasureSpec.getSize(widthSpec);
        float size=android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,13,getResources().getDisplayMetrics());
        if(layout==null||width!=getMeasuredWidth())layout=new Geometry(paint,width,unit,size);
        setMeasuredDimension(width,resolveSize(layout.height,heightSpec));
    }
    static final int amber=0xffffc16b,red=0xffff7979;
    RadioMeter(Main owner){
        super(owner);m=owner;unit=getResources().getDisplayMetrics().density;
        setFocusable(true);setOnClickListener(v->details());
        setContentDescription("Voice level and reception statistics");
        setTooltipText("Call statistics");
    }
    void refresh(){
        boolean show=m.online&&m.master!=null&&!m.diagnostic&&!m.journal.companion()
                &&m.journal.prefs.getBoolean("radioMeter",true);
        setVisibility(show?VISIBLE:GONE);
        if(show)invalidate();
    }
    private Incoming.Call call(){
        Incoming.Call c=m.rx.playing!=null?m.rx.playing:m.rx.receiving!=null&&!m.rx.receiving.ignored?m.rx.receiving:m.rx.last;
        return c!=null&&m.master!=null&&c.destination==m.master.tg?c:null;
    }
    private void text(Canvas c,String s,float x,float y,int ink,Paint.Align align){
        paint.setColor(ink);paint.setTextAlign(align);
        c.drawText(s,x,y,paint);
    }
    private String db(int p){return RadioSignal.display(p);}
    @Override protected void onDraw(Canvas c){
        boolean tx=m.echo.active;
        Incoming.Call a=call();
        boolean live=!tx&&a!=null&&!m.rx.replaying&&(a==m.rx.playing||a==m.rx.receiving);
        RadioSignal s=tx?m.echo.micLevel:a==null?null:a.signal;
        int value=tx||live?s.level(System.nanoTime()):0;
        int w=getWidth();
        paint.setTextSize(layout.type);paint.setTypeface(Typeface.DEFAULT_BOLD);
        String tag=tx?m.echo.pressBadge():live?"RX":a==null?"RX":"LAST";
        text(c,tag,0,layout.baseline,tx?amber:m.mint,Paint.Align.LEFT);
        int shown=tx||live?value:s==null?0:s.highest;
        text(c,db(shown),w,layout.baseline,shown>=32000?red:m.white,Paint.Align.RIGHT);
        float left=layout.left,step=layout.step;
        int lit=Math.min(24,Math.max(0,(RadioSignal.db(value)+49)/2));
        for(int i=0;i<24;i++){
            paint.setColor(i>=lit?0xff345263:i>=22&&(tx||value>=32000)?red:i>=18?amber:m.mint);
            float x=left+i*step;
            c.drawRoundRect(x,layout.barTop,x+step*.76f,layout.barBottom,unit,unit,paint);
        }
        paint.setTypeface(Typeface.DEFAULT);
        String first,second;
        int color=m.muted;
        if(tx){
            first="Mic peak   "+db(s.highest);
            second=s.highest>=32000?"Near limit":"Before gain";
            if(s.highest>=32000)color=red;
        }else if(a==null){
            first="Waiting for voice";second="Stats";
        }else{
            long stats=s.snapshot();
            first=a.iax&&!a.echoLink?"Filled   "+s.filledMs()+" ms":!a.packetCounts()?"Loss unavailable":(a.p25?"Frame loss   ":"Packet loss   ")+RadioSignal.loss(stats);
            second="Underruns   "+s.underruns;
            if(s.filledMs()>0||a.packetCounts()&&RadioSignal.missing(stats)>0)color=amber;
        }
        if(!tx)second+="   ›";
        paint.setTextSize(layout.statSize(paint,w,first,second));
        text(c,first,0,layout.firstY,color,Paint.Align.LEFT);
        text(c,second,w,layout.secondY,!tx&&s!=null&&s.underruns>0?amber:m.muted,Paint.Align.RIGHT);
        if(tx||live)refreshAfter(80);else cancelTick();
    }
    @Override public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info){
        super.onInitializeAccessibilityNodeInfo(info);
        Incoming.Call a=call();
        if(m.echo.active){
            info.setContentDescription(m.echo.pressStatus()+". Microphone peak before gain "+db(m.echo.micLevel.highest));
            info.setClickable(false);
            info.removeAction(android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
        }
        else if(a!=null)info.setContentDescription("Receive peak "+db(a.signal.highest)+
            (a.iax&&!a.echoLink?", filled "+a.signal.filledMs()+" milliseconds":!a.packetCounts()?", packet loss unavailable":(a.p25?", frame loss ":", packet loss ")+RadioSignal.loss(a.signal.snapshot()))+
            ", playback underruns "+a.signal.underruns+". Open call statistics");
    }
    private void details(){
        if(m.form!=null||m.held||m.echo.active||m.switching||m.dial.active)return;
        Incoming.Call a=call();
        Dialog d=new Dialog(m,android.R.style.Theme_Material_Dialog_NoActionBar);
        LinearLayout panel=m.box(false);int pad=m.dp(18);
        panel.setPadding(pad,pad,pad,pad);panel.setBackground(m.shape(m.card,20));
        TextView title=m.label(a==null?"Radio meter":"Receive snapshot",21,m.white);
        title.setTypeface(Typeface.DEFAULT_BOLD);title.setAccessibilityHeading(true);
        panel.addView(title,-1,-2);
        ScrollView scroll=new ScrollView(m);scroll.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
        LinearLayout body=m.box(false);scroll.addView(body);
        panel.addView(scroll,new LinearLayout.LayoutParams(-1,-2,1));
        Master active=m.master;
        String ping=m.online&&active!=null?active.dmrPingText():null;
        if(ping!=null)row(body,"DMR server ping",ping);
        EchoLink link=m.online&&m.master!=null&&m.master.connected?m.master.el:null;
        if(link!=null){
            row(body,"EchoLink route",link.proxy?"Proxy":"Direct");
            row(body,"Voice packets",link.generation==0?"None yet":"Received");
        }
        if(a!=null){
            RadioSignal s=a.signal;
            long bits=s.snapshot(),received=RadioSignal.received(bits),lost=RadioSignal.missing(bits);
            String units=a.p25?"voice frames":"packets";
            if(a.echoLink)row(body,"Voice codec","GSM · 80 ms per packet");
            if(a.m17)row(body,"Voice codec",a.high?"Codec2 3200":"Codec2 1600");
            row(body,"RX peak before gain",db(s.highest));
            long pair;
            boolean leveling;
            synchronized(a){pair=s.averages();leveling=a.leveling;}
            row(body,"Average RX",db(RadioSignal.original(pair)));
            if(leveling)row(body,"After leveling",db(RadioSignal.leveled(pair)));
            else row(body,"Auto leveling","Off");
            row(body,"Full-scale samples",Integer.toString(s.fullScale));
            if(a.packetCounts()){
                row(body,"Received "+units,""+received);
                row(body,"Missing "+units,""+lost);
                row(body,"Estimated loss",RadioSignal.loss(bits));
                if(a.ysf||a.m17||a.timing()==Incoming.Timing.DMR){
                    int restored=a.recovered;
                    row(body,"Recovered late",restored+(restored==1?" packet · ":" packets · ")+((long)restored*a.timing().ms)+" ms");
                }
            }else row(body,"Packet loss","Unavailable");
            if(a.iax&&!a.echoLink)row(body,"Audio filled",s.filledMs()+" ms");
            row(body,"Local queue drops",""+a.dropped);
            row(body,"Playback underruns",""+s.underruns);
            row(body,"Startup buffer",a.margin+" ms");
            row(body,"Peak delivery delay",a.lateMs+(a.lateMs>=240?"+":"")+" ms");
        }
        String note=a==null?"The meter starts with your first call.":a.iax&&!a.echoLink?
            "Filled shows how much audio Conduit generated to bridge short gaps in the IAX timestamps. Longer interruptions may go unfilled. These gaps cannot tell us how many packets were lost.":!a.packetCounts()?
            "This audio stream has no packet counts available.":a.echoLink?
            "EchoLink counts sequence gaps after reordering. Each packet carries four 20 ms voice frames. Late packets can count as missing. Sequence jumps can inflate the estimate.":a.p25?
            "P25 counts missing 20 ms voice frames inside verified blocks. Whole missing blocks can go undetected.":
            "Loss estimates gaps between received voice packets. It cannot detect completely missed calls or every missing start or end.";
        if(a!=null&&(a.ysf||a.m17||a.timing()==Incoming.Timing.DMR))
            note="Loss counts gaps at the reorder deadline. Recovered packets arrived in time to replace queued gaps and still count toward that estimate.";
        if(link!=null&&link.generation==0){
            note="The station answered, but no voice packets have arrived on this connection. The station may be quiet. Try the EchoLink test node 9999 when you’re ready."+
                (link.proxy?"":" If the test is silent too, check Settings → EchoLink for trusted proxy options.");
        }
        TextView help=m.label(note+"\n\nAverages include 20 ms blocks at or above −50 dBFS RMS before leveling. Speaker boost does not affect them. A dash means there is no reading yet.\n\nQueue drops and underruns happen on this device. RX measures decoded voice before leveling and speaker boost. MIC and TX measure microphone input before transmit gain. TX starts when Conduit sends the first voice packet. A full-scale sample reaches the digital limit. It does not prove the caller’s mic clipped.",15,m.muted);
        help.setPadding(0,pad,0,pad);body.addView(help,-1,-2);
        Button close=m.button("Done",m.mint,m.base);close.setOnClickListener(v->d.dismiss());panel.addView(close,-1,m.dp(50));
        d.setContentView(panel);d.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        m.form=d;d.setOnDismissListener(v->{if(m.form==d)m.form=null;});
        d.show();d.getWindow().setLayout(Math.min(m.dp(420),getResources().getDisplayMetrics().widthPixels-m.dp(24)),-2);
    }
    private void row(LinearLayout body,String label,String value){
        LinearLayout line=m.box(true);
        TextView key=m.label(label,16,m.white);key.setGravity(Gravity.START);
        TextView val=m.label(value,16,m.mint);val.setTypeface(Typeface.DEFAULT_BOLD);
        line.setPadding(0,m.dp(10),0,0);
        line.addView(key,new LinearLayout.LayoutParams(0,-2,1));line.addView(val,-2,-2);
        body.addView(line,-1,-2);
    }
}
