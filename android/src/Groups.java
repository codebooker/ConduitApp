package local.relay.voice;
import android.content.*;
import android.widget.*;
import android.view.*;
import android.app.*;
import org.json.*;
import java.util.*;
import android.speech.tts.*;
import java.io.*;
import java.util.concurrent.ConcurrentHashMap;
import android.util.Log;

final class Groups {
    final Main ui;
    final SharedPreferences prefs;
    final ArrayList<Integer> numbers=new ArrayList<>();
    final Map<Integer,String> names=new HashMap<>();
    int selected,anchor;
    TextToSpeech engine;
    private String voiceKey;
    private final Map<String,File> pending=new ConcurrentHashMap<>();
    private volatile Map<Integer,File> ready=Collections.emptyMap();
    Groups(Main m){
        ui=m;prefs=m.getSharedPreferences("favorites",0);
        try{
            JSONArray entries=new JSONArray(prefs.getString("list","[[91,\"Worldwide\"],[3100,\"USA\"]]"));
            for(int i=0;i<entries.length();i++){
                JSONArray e=entries.getJSONArray(i);int n=e.getInt(0);
                if(!Destination.favorite(n)||names.containsKey(n))continue;
                names.put(n,e.optString(1,Destination.target(n)));numbers.add(n);
            }
        }catch(Exception ignored){}
        if(numbers.isEmpty()){numbers.add(91);names.put(91,"Worldwide");}
        if(!prefs.contains("dual")){
            for(int n:new int[]{-103,-3003})if(!names.containsKey(n)){numbers.add(n);names.put(n,Destination.target(n));}
        }
        selected=prefs.getInt("selected",91);
        if(!numbers.contains(selected))selected=numbers.get(0);
        anchor=selected;
        try{
            engine=new TextToSpeech(m.getApplicationContext(),s->new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{
                if(s!=TextToSpeech.SUCCESS||engine==null)return;
                try{
                    Set<Voice> voices=engine.getVoices();
                    if(voices==null)return;
                    Voice preferred=engine.getVoice();
                    ArrayList<Voice> local=new ArrayList<>();
                    for(Voice v:voices)if(v.getLocale().getLanguage().equals("en")&&!v.isNetworkConnectionRequired()
                            &&!v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))local.add(v);
                    local.sort(Comparator.comparingInt(v->v.equals(preferred)?0:Locale.US.equals(v.getLocale())?1:2));
                    for(Voice v:local){
                        if(engine.setVoice(v)!=TextToSpeech.SUCCESS)continue;
                        voiceKey=engine.getDefaultEngine()+"/"+v.getName();
                        engine.setOnUtteranceProgressListener(new UtteranceProgressListener(){
                            public void onStart(String id){}
                            public void onDone(String id){finish(id,true);}
                            public void onError(String id){finish(id,false);}
                            public void onStop(String id,boolean interrupted){finish(id,false);}
                        });
                        synthesize();
                        return;
                    }
                }catch(RuntimeException ignored){Log.w("RelayVoice","Offline voice unavailable");}
            }));
        }catch(RuntimeException ignored){Log.w("RelayVoice","Speech engine unavailable");}
    }
    private void finish(String id,boolean success){
        File dest=pending.remove(id);
        if(dest==null)return;
        File tmp=new File(dest.getParentFile(),id);
        if(!success||tmp.length()<244||!tmp.renameTo(dest))tmp.delete();
    }
    void close(){
        if(engine!=null)engine.shutdown();
        engine=null;voiceKey=null;
        for(String id:pending.keySet())finish(id,false);
    }
    void select(int n){
        selected=n;
        if(numbers.contains(n)){anchor=n;prefs.edit().putInt("selected",n).apply();}
    }
    String name(int n){return names.getOrDefault(n,"Talkgroup");}

    int dmr(){return LoginInput.brandMeisterTarget(selected,numbers);}
    String title(int n){return n<0?Destination.target(n):name(n)+"  ·  "+(Destination.direct(n)?"Direct":Destination.homebrew(n)?Destination.target(n):String.valueOf(n));}
    int step(int n,int direction){
        return FavoriteOrder.step(numbers,selected,anchor,n,direction);
    }
    void synthesize(){
        if(engine==null||voiceKey==null||ui.dial==null||ui.dial.voice==Dial.OFF)return;
        File folder=new File(ui.getCacheDir(),"favorite-speech");
        if(!folder.isDirectory()&&!folder.mkdirs())return;
        Map<Integer,File> next=new HashMap<>();
        ArrayList<Integer> order=new ArrayList<>(numbers);
        order.remove(Integer.valueOf(selected));
        order.add(0,selected);order.add(1,0);
        for(int n:order){
            if(n!=0&&!Destination.favorite(n))continue;
            String phrase=FavoriteSpeech.phrase(n,name(n));
            String key=UUID.nameUUIDFromBytes((voiceKey+"|"+phrase).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            File dest=new File(folder,key+".wav");
            next.put(n,dest);
            if(dest.isFile()||pending.containsValue(dest))continue;
            String id=UUID.randomUUID()+".tmp";
            pending.put(id,dest);
            try{
                if(engine.synthesizeToFile(phrase,new android.os.Bundle(),new File(folder,id),id)!=TextToSpeech.SUCCESS)
                    finish(id,false);
            }catch(RuntimeException ignored){finish(id,false);}
        }
        ready=next;
    }
    // Never wait for a speech engine on the radio worker. Only completed files are visible.
    short[] read(int n){
        File file=ready.get(n);
        if(file!=null&&file.isFile()){
            try(DataInputStream input=new DataInputStream(new FileInputStream(file))){
                long length=file.length();
                if(length>=244&&length<=3000000){
                    byte[] bytes=new byte[(int)length];input.readFully(bytes);
                    short[] pcm=FavoriteSpeech.samples(bytes);
                    if(pcm!=null)return pcm;
                }
                file.delete();
            }catch(IOException ignored){}
        }
        return FavoriteSpeech.cue(n==0);
    }
    boolean hasVoice(){return voiceKey!=null;}
    void picker(){RadioPages.open(ui,0);}
    void edit(){RadioPages.open(ui,1);}
}
