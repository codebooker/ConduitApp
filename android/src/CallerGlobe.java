package local.relay.voice;

import android.content.res.AssetManager;
import android.graphics.*;
import android.os.Handler;
import android.os.Looper;
import java.io.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Static, caller-centered view of the logbook coastline. Never render on the audio or UI thread. */
final class CallerGlobe {
    private static final ExecutorService worker=Executors.newSingleThreadExecutor();
    private static byte[] coast;
    static void render(AssetManager assets,String grid,Consumer<Bitmap> show){
        worker.execute(()->{
            if(coast==null){
                try(DataInputStream in=new DataInputStream(assets.open("coast.dat"))){
                    byte[] data=new byte[720*2880];
                    in.readFully(data);
                    coast=data;
                }catch(IOException unavailable){return;}
            }
            Bearing point=new Bearing(grid);
            GlobeModel.Camera camera=new GlobeModel.Camera();
            camera.center(point.lat,point.lon);
            int n=160,r=n/2;
            int[] pixels=new int[n*n];
            for(int j=0;j<n;j++)for(int i=0;i<n;i++){
                double x=(i+.5-r)/r,y=(j+.5-r)/r;
                if(x*x+y*y<=1)pixels[j*n+i]=camera.landAt(coast,x,y)?0xff3aa391:0xff0b4568;
            }
            Bitmap image=Bitmap.createBitmap(n,n,Bitmap.Config.ARGB_8888);
            image.setPixels(pixels,0,n,0,0,n,n);
            Canvas canvas=new Canvas(image);
            Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setShader(new RadialGradient(r,r,r,0x00000000,0x66001222,Shader.TileMode.CLAMP));
            canvas.drawCircle(r,r,r,paint);
            paint.setShader(null);
            paint.setStyle(Paint.Style.STROKE);
            paint.setColor(0x80ffffff);paint.setStrokeWidth(2);
            canvas.drawCircle(r,r,r-1,paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);canvas.drawCircle(r,r,12,paint);
            paint.setColor(0xffff921a);canvas.drawCircle(r,r,8,paint);
            new Handler(Looper.getMainLooper()).post(()->show.accept(image));
        });
    }
}
