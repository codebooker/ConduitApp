package local.relay.voice;
import android.app.Dialog;
import android.hardware.Camera;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.*;
import java.util.concurrent.*;

@SuppressWarnings("deprecation")
final class PairScanner extends Dialog implements SurfaceHolder.Callback {
    final Main m;
    final DeviceSync sync;
    final WrlPage wrl;
    final DigiPage digi;
    final TextView info;
    final ExecutorService thread=Executors.newSingleThreadExecutor();
    Camera camera;
    boolean finished;
    PairScanner(WrlPage page){this(page.m,null,page,null);}
    PairScanner(DigiPage page){this(page.m,null,null,page);}
    PairScanner(DeviceSync transfer){this(transfer.m,transfer,null,null);}
    private PairScanner(Main ui,DeviceSync transfer,WrlPage page,DigiPage digi){
        super(ui,android.R.style.Theme_Material_NoActionBar);
        m=ui;sync=transfer;wrl=page;this.digi=digi;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout root=m.box(false);root.setBackgroundColor(m.base);root.setPadding(m.dp(14),m.dp(16),m.dp(14),m.dp(16));
        root.addView(m.label(digi!=null?"Scan DigiQSL token":wrl!=null?"Scan WRL key":"Scan other device",24,m.white));
        info=m.label(digi!=null?"Center your private DigiQSL code.":wrl!=null?"Center the private code from the Conduit WRL tool.":"Use the code on your other Conduit screen.",17,m.mint);
        info.setPadding(0,16,0,30);root.addView(info);
        SurfaceView preview=new SurfaceView(m);preview.getHolder().addCallback(this);
        root.addView(preview,new LinearLayout.LayoutParams(-1,0,1));
        Button manual=m.button("Enter manually",m.card,m.mint);
        manual.setMinHeight(m.dp(50));manual.setOnClickListener(v->{dismiss();if(digi!=null)digi.show();else wrl.show();});
        if(sync==null)root.addView(manual,-1,-2);
        Button cancel=m.button("Back",m.card,m.white);cancel.setOnClickListener(v->{dismiss();if(digi!=null)digi.show();if(wrl!=null)wrl.show();});m.add(root,cancel,52);
        ScreenInsets.apply(root);setContentView(root);setOnDismissListener(d->{finished=true;release();thread.shutdownNow();if(m.scanner==this)m.scanner=null;});
    }
    @Override public void dismiss(){finished=true;super.dismiss();}
    void release(){
        Camera c=camera;camera=null;
        if(c!=null){try{c.setPreviewCallback(null);c.stopPreview();}catch(Exception ignored){}c.release();}
    }
    public void surfaceDestroyed(SurfaceHolder holder){release();}
    public void surfaceChanged(SurfaceHolder h,int f,int w,int t){}
    public void surfaceCreated(SurfaceHolder holder){
        try{
            camera=Camera.open();
            Camera.Parameters p=camera.getParameters();
            Camera.Size size=Collections.min(p.getSupportedPreviewSizes(),Comparator.comparingInt(s->Math.abs(s.width-1280)+Math.abs(s.height-720)));
            p.setPreviewSize(size.width,size.height);p.setPreviewFormat(android.graphics.ImageFormat.NV21);
            if(p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
            camera.setParameters(p);camera.setDisplayOrientation(90);
            camera.setPreviewDisplay(holder);camera.startPreview();if(sync!=null)android.util.Log.i("ConduitSync","Camera ready");next();
        }catch(Exception e){release();if(sync!=null)android.util.Log.i("ConduitSync","Camera unavailable");info.setText(sync!=null?"Camera unavailable. Check camera access.":"Camera unavailable. Try manual pairing.");}
    }
    void next(){
        if(finished||camera==null)return;
        camera.setOneShotPreviewCallback((bytes,c)->{
            if(c!=camera||finished)return;
            Camera.Size s=c.getParameters().getPreviewSize();
            thread.execute(()->{
                String code="";
                try{
                    PlanarYUVLuminanceSource y=new PlanarYUVLuminanceSource(bytes,s.width,s.height,0,0,s.width,s.height,false);
                    code=new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(y))).getText();
                }catch(Exception ignored){}
                final String result=code;
                m.runOnUiThread(()->{
                    if(finished||camera!=c)return;
                    if(digi!=null){
                        String token=DigiQsl.scan(result);
                        if(!token.isEmpty()){dismiss();digi.show(token);return;}
                        if(!result.isEmpty())info.setText("Use a Conduit DigiQSL code.");
                        info.postDelayed(this::next,130);return;
                    }
                    if(wrl!=null){
                        String token=WrlPage.fromCode(result);
                        if(!token.isEmpty()){dismiss();wrl.scanned(token);return;}
                        if(!result.isEmpty())info.setText("Scan a Conduit WRL code with a live key.");
                        info.postDelayed(this::next,130);return;
                    }
                    if(sync!=null){
                        if(result.startsWith("CONDUIT1:")||result.startsWith("CONDUIT2:")||result.startsWith("CONDUIT3:")){dismiss();sync.scanned(result);return;}
                        if(!result.isEmpty())info.setText("Use a Conduit device code.");
                        info.postDelayed(this::next,120);return;
                    }
                });
            });
        });
    }
}
