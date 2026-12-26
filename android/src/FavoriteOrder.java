package local.relay.voice;

import java.util.List;
import java.util.Collections;

/** Keep the selected destination tied to a row while offline edits are staged. */
final class FavoriteOrder {
    private int selected;
    FavoriteOrder(int active){selected=active;}
    int selected(){return selected;}
    void restore(int previous){selected=previous;}
    void replace(int original,int next){if(original==selected)selected=next;}
    void removed(int removed,List<Integer> remaining,int index){
        if(remaining.isEmpty())throw new IllegalArgumentException();
        if(selected==removed)selected=remaining.get(Math.min(index,remaining.size()-1));
    }
    int afterEdit(List<Integer> order,int active,boolean connected,boolean wasFavorite){
        if(!wasFavorite&&!order.isEmpty())return active;
        return resolve(order,active,connected);
    }
    int resolve(List<Integer> order,int active,boolean connected){
        if(order.isEmpty()||connected&&!order.contains(active))throw new IllegalStateException();
        if(connected)return active;
        return order.contains(selected)?selected:order.get(0);
    }
    // While tuned away, browse as if the temporary destination were just
    // after the last favorite. Never insert it into the persisted order.
    static int step(List<Integer> order,int active,int anchor,int cursor,int direction){
        if(direction!=1&&direction!=-1||order.isEmpty())throw new IllegalArgumentException();
        int i=order.indexOf(cursor),size=order.size();
        if(!order.contains(active)){
            int at=order.indexOf(anchor);
            if(at<0)at=0;
            int after=(at+1)%size;
            if(cursor==active)return order.get(direction<0?at:after);
            if(direction>0?i==at:i==after)return active;
        }
        if(i<0)return order.get(direction>0?0:size-1);
        return order.get(Math.floorMod(i+direction,size));
    }
    static boolean move(List<Integer> order,int value,int direction){
        int i=order.indexOf(value);
        if(i<0||(direction!=1&&direction!=-1)||i+direction<0||i+direction>=order.size())return false;
        Collections.swap(order,i,i+direction);return true;
    }
}
