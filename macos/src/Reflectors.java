package local.relay.voice;

import javax.swing.*;
import java.awt.*;
import java.util.*;
import java.util.List;

final class Reflectors extends JPanel {
    record Row(String label,String modules,int destination){
        public String toString(){return label;}
    }
    final List<Row> all=new ArrayList<>();
    final DefaultListModel<Row> visible=new DefaultListModel<>();
    final JList<Row> list=new JList<>(visible);
    final JTextField search=new JTextField();
    final JComboBox<String> network=new JComboBox<>(new String[]{"M17","System Fusion","P25","NXDN","BrandMeister"});
    final JComboBox<String> module=new JComboBox<>();
    final JLabel message=new JLabel();
    final JButton tune,save;
    String state="";
    final Conduit ui;
    int generation;
    Reflectors(Conduit ui){
        super(new BorderLayout(8,8));this.ui=ui;
        setBorder(BorderFactory.createEmptyBorder(10,10,10,10));
        var top=new JPanel(new BorderLayout(8,0));
        top.add(network,BorderLayout.WEST);top.add(search);top.add(Conduit.button("Refresh",this::load),BorderLayout.EAST);
        add(top,BorderLayout.NORTH);
        search.putClientProperty("JTextField.placeholderText","Search name or number");
        list.setFixedCellHeight(30);add(new JScrollPane(list));
        var bar=new JPanel(new BorderLayout(8,4));
        var actions=new JPanel(new FlowLayout(FlowLayout.RIGHT,6,0));
        bar.add(message);bar.add(actions,BorderLayout.EAST);actions.add(module);
        actions.add(tune=Conduit.button("Tune",()->{
            var row=list.getSelectedValue();if(row==null)return;
            if(row.destination()!=0)ui.tune(row.destination());
            else if(module.getSelectedItem()!=null)ui.tune(Destination.m17Code(row.label().substring(0,7)+module.getSelectedItem()));
        }));
        actions.add(save=Conduit.button("Add favorite",()->{
            var row=list.getSelectedValue();if(row==null)return;
            if(row.destination()!=0)ui.saveFavorite(row.destination());
            else if(module.getSelectedItem()!=null)ui.saveFavorite(Destination.m17Code(row.label().substring(0,7)+module.getSelectedItem()));
        }));
        add(bar,BorderLayout.SOUTH);
        list.addListSelectionListener(e->{
            module.removeAllItems();var row=list.getSelectedValue();
            if(row!=null)for(char m:row.modules().toCharArray())module.addItem(""+m);
            tune.setEnabled(row!=null);save.setEnabled(row!=null);
        });
        Conduit.watch(search,this::filter);network.addActionListener(e->load());load();
    }
    void filter(){
        visible.clear();String needle=search.getText().toLowerCase(Locale.ROOT);
        for(var row:all)if(row.label().toLowerCase(Locale.ROOT).contains(needle))visible.addElement(row);
        if(!visible.isEmpty())list.setSelectedIndex(0);
        tune.setEnabled(!visible.isEmpty());save.setEnabled(!visible.isEmpty());
        String status=!state.isEmpty()?state:all.isEmpty()?"Directory is empty":visible.isEmpty()?"No matching destinations":
            network.getSelectedIndex()==0?"DVRef  ·  CC BY 4.0     Module":visible.size()+" destinations";
        message.setText(status);message.setToolTipText(status);
    }
    void load(){
        int token=++generation,kind=network.getSelectedIndex();
        state="";all.clear();search.setText("");filter();module.setVisible(kind==0);
        if(kind==0){
            for(var e:ui.station.hosts.entries.values())all.add(new Row(e.ref+"   "+e.country+"   "+e.name,e.modules,0));
            filter();return;
        }
        state="Loading public directory…";filter();
        Thread.ofVirtual().start(()->{
            var result=new ArrayList<Row>();
            try{
                if(kind==4){
                    var c=(java.net.HttpURLConnection)java.net.URI.create("https://api.brandmeister.network/v2/talkgroup/").toURL().openConnection();
                    c.setConnectTimeout(5000);c.setReadTimeout(9000);c.setInstanceFollowRedirects(false);
                    try(var in=c.getInputStream()){
                        byte[] data=in.readNBytes(4194305);
                        if(data.length>4194304)throw new java.io.IOException("Directory too large");
                        var names=new org.json.JSONObject(new String(data,java.nio.charset.StandardCharsets.UTF_8));
                        for(String key:names.keySet())if(LoginInput.group(key))result.add(new Row("TG "+key+"    "+names.optString(key),"",Integer.parseInt(key)));
                        result.sort(Comparator.comparingInt(Row::destination));
                    }finally{c.disconnect();}
                }else{
                    var entries=kind==3?YsfHosts.nxdn(()->true):YsfHosts.directory(kind==2,()->true);
                    for(var e:entries.values()){
                        int d=QuickTune.parse(e.id,kind==1?QuickTune.Mode.YSF:kind==2?QuickTune.Mode.P25:QuickTune.Mode.NXDN);
                        if(d!=0)result.add(new Row(Destination.target(d)+"    "+e.name,"",d));
                    }
                    result.sort(Comparator.comparing(Row::label));
                }
                SwingUtilities.invokeLater(()->{if(generation==token){state="";all.addAll(result);filter();}});
            }catch(Exception ex){SwingUtilities.invokeLater(()->{if(generation==token){state="Directory unavailable. Try Refresh.";filter();}});}
        });
    }
}
