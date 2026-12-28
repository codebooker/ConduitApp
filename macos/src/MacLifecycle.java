package local.relay.voice;

import java.awt.Desktop;
import java.awt.desktop.SystemSleepEvent;
import java.awt.desktop.SystemSleepListener;
import java.awt.event.WindowEvent;

final class MacLifecycle {
    static native long mouseStamp();
    static void install(Conduit app){
        Desktop desktop=Desktop.getDesktop();
        if(desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)){
            desktop.setQuitHandler((event,response)->{
                response.cancelQuit();
                if(app.isDisplayable())app.dispatchEvent(new WindowEvent(app,WindowEvent.WINDOW_CLOSING));
            });
        }
        if(desktop.isSupported(Desktop.Action.APP_EVENT_SYSTEM_SLEEP)){
            desktop.addAppEventListener(new SystemSleepListener(){
                private void release(){
                    app.release();
                    app.accessory.release();
                    app.hotkey.release();
                    app.hotkey.epoch.incrementAndGet();
                }
                public void systemAboutToSleep(SystemSleepEvent event){release();}
                public void systemAwoke(SystemSleepEvent event){release();}
            });
        }
    }
}
