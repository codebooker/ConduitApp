package local.relay.voice;
import android.content.Context;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;

final class Whisper {
    static final ExecutorService jobs=Executors.newSingleThreadExecutor();
    static volatile ModelTransfer active;
    static volatile String last="";
    private static volatile HttpsURLConnection connection;
    static final String URL_MODEL="https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny.en.bin?download=true";
    static final long SIZE=77704715;
    static final String SHA="921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f";
    final File model;
    static final String INVALID="Whisper model failed verification. Download it again.";
    static volatile boolean checking;
    private static volatile boolean verified;
    Whisper(Context c){
        model=new File(c.getFilesDir(),"tiny.en.bin");
        synchronized(Whisper.class){
            if(active==null&&!checking&&!verified&&model.exists()){
                checking=true;
                jobs.execute(()->{
                    try{verifyForLoad();}
                    finally{checking=false;}
                });
            }
        }
    }
    boolean ready(){return verified&&model.length()==SIZE;}
    // All model installation, verification and transcription use the same serial worker.
    boolean verifyForLoad(){
        boolean ok=new ModelTransfer(SIZE,SHA).verified(model);
        if(!ok)last=INVALID;
        else if(INVALID.equals(last))last="";
        verified=ok;
        return ok;
    }
    void install(){
        synchronized(Whisper.class){
            if(active!=null||checking||ready())return;
            verified=false;
            ModelTransfer transfer=new ModelTransfer(SIZE,SHA);
            last="";active=transfer;
            jobs.execute(()->run(transfer));
        }
    }
    static synchronized void cancel(ModelTransfer transfer){
        if(transfer==null||transfer!=active||!transfer.cancel())return;
        HttpsURLConnection c=connection;
        if(c!=null)new Thread(()->{try{c.disconnect();}catch(RuntimeException ignored){}},"Cancel model download").start();
    }
    private void run(ModelTransfer transfer){
        String status="";
        try{
            File part=new File(model.getPath()+".part");
            if(part.exists()&&!part.delete())throw new ModelTransfer.Failure("Could not clear the previous download.");
            if(model.getParentFile().getUsableSpace()<SIZE)throw new ModelTransfer.Failure("Free up at least 75 MiB on the device.");
            fetch(transfer);
            if(!verifyForLoad())status=INVALID;
        }catch(ModelTransfer.Failure e){status=e.getMessage();}
        catch(SocketTimeoutException e){status="Download timed out. Check your connection.";}
        catch(Exception e){status="Download interrupted. Check your connection and storage.";}
        finally{
            synchronized(Whisper.class){
                last=transfer.canceled?ModelTransfer.CANCELED:status;
                active=null;
            }
        }
    }
    private void fetch(ModelTransfer transfer)throws Exception{
        URL url=new URL(URL_MODEL);
        for(int i=0;i<6;i++){
            transfer.check();
            HttpsURLConnection c=(HttpsURLConnection)url.openConnection();
            try{
                connection=c;transfer.check();
                c.setInstanceFollowRedirects(false);c.setConnectTimeout(15000);c.setReadTimeout(40000);
                c.setRequestProperty("Accept-Encoding","identity");
                int code=c.getResponseCode();
                if(code>=300&&code<400){
                    url=new URL(url,c.getHeaderField("Location"));
                    if(!"https".equals(url.getProtocol()))throw new ModelTransfer.Failure("Insecure download address blocked.");
                    continue;
                }
                if(code!=200)throw new ModelTransfer.Failure("Model server returned HTTP "+code+". Try again later.");
                try(InputStream in=c.getInputStream()){transfer.receive(model,in);}
                return;
            }finally{connection=null;c.disconnect();}
        }
        throw new ModelTransfer.Failure("Too many redirects. Try again later.");
    }
}
