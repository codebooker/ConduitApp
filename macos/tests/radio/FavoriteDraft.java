package local.relay.voice;

import java.util.Arrays;

/** Transient form values. A DMR number is never copied into another network's field. */
final class FavoriteDraft {
    final String[] codes=new String[15],labels=new String[15];
    final int initial;
    final String code,label;
    FavoriteDraft(int original,String name){
        Arrays.fill(codes,"");Arrays.fill(labels,"");
        initial=Destination.nxdn(original)?14:Destination.echoLink(original)?13:Destination.node(original)?12:Destination.asl(original)?11:Destination.iax(original)?10:Destination.p25(original)?9:Destination.ysf(original)?8:Destination.m17(original)?4:original<0?2:Destination.homebrew(original)?Destination.network(original).kind:Destination.direct(original)?1:0;
        code=original==0?"":original<0?Destination.target(original):Integer.toString(Destination.number(original));
        label=original==0||initial==2||initial==4||initial>=8||name==null?"":name;
        remember(initial,code,label);
    }
    void remember(int kind,String value,String name){
        codes[kind]=value;labels[kind]=kind==2||kind==4||kind>=8?"":name;
    }
    String suggested="";
    boolean detachSuggestion(String value){
        boolean clear=!suggested.isEmpty()&&suggested.equals(value);
        suggested="";
        return clear;
    }
    boolean changed(){
        for(int k=0;k<codes.length;k++){
            if(!codes[k].equals(k==initial?code:"")||!labels[k].equals(k==initial?label:""))return true;
        }
        return false;
    }
}
