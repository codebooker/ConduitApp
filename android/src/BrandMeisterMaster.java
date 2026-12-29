package local.relay.voice;

import android.app.AlertDialog;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;

final class BrandMeisterMaster {
    // Offline snapshot of https://api.brandmeister.network/v2/master
    private static final String[][] masters={
        {"Australia","5051"},
        {"Austria","2322"},
        {"Belgium","2061"},
        {"Brazil","7242"},
        {"Bulgaria","2841"},
        {"Canada","3021"},
        {"Chile","7301"},
        {"China","4602"},
        {"Czechia","2302"},
        {"Denmark","2382"},
        {"Finland","2441"},
        {"France","2081"},
        {"France","2082"},
        {"Germany","2621"},
        {"Germany","2622"},
        {"Greece","2022"},
        {"Hungary","2162"},
        {"Ireland","2721"},
        {"Israel","4251"},
        {"Italy","2222"},
        {"Malaysia","5021"},
        {"Mexico","3341"},
        {"Netherlands","2041"},
        {"Norway","2421"},
        {"Philippines","5151"},
        {"Poland","2602"},
        {"Portugal","2682"},
        {"Romania","2262"},
        {"Russia","2502"},
        {"Russia","2503"},
        {"Slovenia","2931"},
        {"South Africa","6551"},
        {"South Korea","4501"},
        {"Spain","2141"},
        {"Sweden","2402"},
        {"Switzerland","2282"},
        {"United Kingdom","2341"},
        {"United States","3102"},
        {"United States","3103"},
        {"United States","3104"},
    };
    private static final int CUSTOM=masters.length;
    private static final String[] labels=new String[CUSTOM+1];
    static {
        for(int i=0;i<CUSTOM;i++)labels[i]=masters[i][0]+" · "+masters[i][1];
        labels[CUSTOM]="Custom hostname";
    }

    private static String hostname(int index){
        return masters[index][1]+".master.brandmeister.network";
    }

    static void attach(Main m,LinearLayout body,EditText host){
        Button picker=m.button("",m.card,m.mint);
        body.addView(picker,body.indexOfChild(host),new LinearLayout.LayoutParams(-1,-2));
        int current=CUSTOM;
        for(int i=0;i<CUSTOM;i++){
            if(hostname(i).equalsIgnoreCase(host.getText().toString())){current=i;break;}
        }
        select(picker,host,current);
        picker.setOnClickListener(v->{
            if(!host.isEnabled())return;
            new AlertDialog.Builder(m).setTitle("Choose a nearby master")
                .setSingleChoiceItems(labels,(Integer)picker.getTag(),(dialog,index)->{
                    dialog.dismiss();
                    if(!host.isEnabled()||index==(Integer)picker.getTag())return;
                    host.setText(index==CUSTOM?"":hostname(index));
                    host.setError(null);
                    select(picker,host,index);
                    if(index==CUSTOM)host.requestFocus();
                }).setNegativeButton("Cancel",null).show();
        });
    }

    private static void select(Button picker,EditText host,int index){
        picker.setText(labels[index]+"  ▾");
        picker.setTag(index);
        host.setVisibility(index==CUSTOM?View.VISIBLE:View.GONE);
    }
}
