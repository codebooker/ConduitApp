package local.relay.voice;

import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;

/** Full-screen tabs share the Activity surface. A dismissed Android window can
 * otherwise obscure the radio while touches already reach the controls below. */
abstract class TabPage {
    private final Main owner;
    LinearLayout surface;
    private Runnable cleanup;
    TabPage(Main owner){this.owner=owner;}
    abstract public void onBackPressed();
    public boolean dispatchKeyEvent(KeyEvent event){return false;}
    public void onWindowFocusChanged(boolean focused){}
    void onClose(Runnable action){cleanup=action;}
    boolean isShowing(){return surface!=null&&surface.getParent()!=null;}
    void show(){owner.tabs.push(this);}
    void dismiss(){owner.tabs.remove(this);}

    static final class Host extends FrameLayout {
        private final Main main;
        private final java.util.ArrayList<TabPage> stack=new java.util.ArrayList<>();
        Host(Main owner){super(owner);main=owner;}
        TabPage top(){return stack.isEmpty()?null:stack.get(stack.size()-1);}
        void home(View radio){
            if(getChildCount()>0)removeViewAt(0);
            radio.setVisibility(top()==null?VISIBLE:INVISIBLE);
            addView(radio,0,new LayoutParams(-1,-1));
        }
        void push(TabPage page){
            if(page.isShowing())return;
            main.controls.blur();
            if(top()!=null)top().onWindowFocusChanged(false);
            getChildAt(getChildCount()-1).setVisibility(INVISIBLE);
            stack.add(page);
            addView(page.surface,new LayoutParams(-1,-1));
            page.surface.requestApplyInsets();
            if(page instanceof RadioPages&&((RadioPages)page).screen==RadioPages.GO){
                page.surface.post(()->{
                    View input=page.surface.findFocus();
                    if(top()==page&&input instanceof EditText)
                        main.getSystemService(InputMethodManager.class).showSoftInput(input,0);
                });
            }
        }
        void remove(TabPage page){
            boolean current=top()==page;
            if(!stack.remove(page))return;
            if(current&&page.surface.hasFocus())
                main.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(),0);
            removeView(page.surface);
            // Closing the last tab exposes Home without a window focus callback.
            if(current&&top()==null)main.controls.returnedHome();
            if(current)getChildAt(getChildCount()-1).setVisibility(VISIBLE);
            if(page.cleanup!=null)page.cleanup.run();
            if(current&&top()!=null&&!main.isDestroyed())top().onWindowFocusChanged(true);
        }
        void close(){while(top()!=null)remove(top());}
    }
}
