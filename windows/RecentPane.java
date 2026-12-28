package local.relay.voice;

import java.awt.*;
import java.awt.event.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import javax.swing.*;
import static local.relay.voice.Conduit.*;
import static local.relay.voice.Skin.*;

final class RecentPane extends StationSplit {
    static final DateTimeFormatter UTC=DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);
    final Desk desk;
    enum Field {
        NAME("Caller name"), DESTINATION("Destination"), LOCATION("Location"), GRID("Grid"),
        DISTANCE("Distance"), DURATION("Duration"), TIME("Time (UTC)");
        final String title;
        Field(String title){this.title=title;}
    }
    final java.util.EnumSet<Field> selected=java.util.EnumSet.noneOf(Field.class);
    void saveColumns(){
        for(var field:Field.values())desk.ui.prefs.putBoolean("recent."+field.name(),selected.contains(field));
        refresh();history.revalidate();history.repaint();
    }
    JPopupMenu columnMenu(){
        var menu=new JPopupMenu();
        for(var field:Field.values()){
            var option=new JCheckBoxMenuItem(field.title,selected.contains(field));
            option.putClientProperty("CheckBoxMenuItem.doNotCloseOnMouseClick",true);
            option.addActionListener(e->{
                if(option.isSelected())selected.add(field);else selected.remove(field);
                saveColumns();
            });
            menu.add(option);
        }
        menu.addSeparator();
        menu.add("Show all").addActionListener(e->{selected.addAll(java.util.EnumSet.allOf(Field.class));saveColumns();});
        return menu;
    }
    JPanel heading(){
        var title=label("Recently heard",16,WHITE);
        var columns=link("Columns",()->{});
        title.setToolTipText("Recently heard");
        columns.setToolTipText("Choose Recently heard columns");
        columns.getAccessibleContext().setAccessibleName("Choose Recently heard columns");
        columns.setFocusPainted(true);
        columns.addActionListener(e->{
            var menu=columnMenu();
            menu.show(columns,columns.getWidth()-menu.getPreferredSize().width,columns.getHeight());
        });
        var all=link("View all",desk::recentStations);
        for(var button:new JButton[]{columns,all}){
            button.setMargin(new Insets(5,4,5,4));
            button.putClientProperty("JComponent.minimumWidth",0);
        }
        columns.setMargin(new Insets(2,4,2,4));
        var tools=clear(new FlowLayout(FlowLayout.RIGHT,4,0));
        tools.add(columns);tools.add(all);
        var row=clear(new BorderLayout(4,0){
            public void layoutContainer(Container parent){
                int titleWidth=title.getFontMetrics(title.getFont()).stringWidth("Recently heard");
                boolean compact=parent.getWidth()<titleWidth+all.getPreferredSize().width+
                    columns.getFontMetrics(columns.getFont()).stringWidth("Columns")+58;
                if(compact!=(columns.getIcon()!=null)){
                    columns.setText(compact?"":"Columns");columns.setIcon(compact?glyph(7):null);
                }
                title.setText(parent.getWidth()<titleWidth+tools.getPreferredSize().width+8?"Recent":"Recently heard");
                super.layoutContainer(parent);
            }
        });
        row.add(title);row.add(tools,BorderLayout.EAST);return row;
    }
    final ArrayList<Line> lines=new ArrayList<>();
    final JLabel[] heads=new JLabel[6];
    final JPanel history=new JPanel(null){
        @Override public void doLayout(){refresh();}
    };
    RecentPane(Desk desk,JPanel globe,JPanel recent){
        super(VERTICAL_SPLIT,globe,recent,desk.ui.prefs);
        this.desk=desk;
        for(var field:Field.values())if(desk.ui.prefs.getBoolean("recent."+field.name(),
            field!=Field.DISTANCE||desk.ui.prefs.getBoolean("speakerDistance",true)))selected.add(field);
        recent.add(heading(),BorderLayout.NORTH);
        history.setOpaque(false);recent.add(history);
        String[] titles={"Caller · Destination","Location","Grid","Distance","Duration","Time (UTC)"};
        for(int i=0;i<heads.length;i++){
            heads[i]=label(titles[i],12,MINT);
            if(i>=3)heads[i].setHorizontalAlignment(SwingConstants.RIGHT);
            history.add(heads[i]);
        }
        setBorder(null);setBackground(NAVY);setDividerSize(18);setResizeWeight(1);
        getAccessibleContext().setAccessibleName("Globe and recently heard divider");
        globe.setMinimumSize(new Dimension(0,206));
        recent.setMinimumSize(new Dimension(0,130));
    }
    // Reserve numeric columns first, then share the rest between caller and location.
    int[] columns(int width,FontMetrics fm){
        int unit=fm.stringWidth("0");
        int[] sizes=new int[6];
        int free=width;
        if(selected.contains(Field.TIME)){
            sizes[5]=fm.stringWidth(width<325?"00:00":"00:00 UTC")+6;free-=sizes[5]+12;
        }
        if(selected.contains(Field.DURATION)&&free>=unit*36){sizes[4]=unit*8;free-=sizes[4]+12;}
        int reserve=unit*(selected.contains(Field.LOCATION)?42:20);
        int range=fm.stringWidth("≈ 20,000 km")+6;
        if(selected.contains(Field.DISTANCE)&&free>=reserve+range+12){sizes[3]=range;free-=range+12;}
        int locator=fm.stringWidth("≈ WW00WW")+3;
        if(selected.contains(Field.GRID)&&free>=reserve+locator+12){sizes[2]=locator;free-=locator+12;}
        if(selected.contains(Field.LOCATION)&&free>=unit*42){sizes[1]=free/2;free-=sizes[1]+12;}
        sizes[0]=Math.max(0,free);
        return sizes;
    }
    static void layoutCells(JLabel[] cells,int[] widths,int y,int height){
        int x=0;
        for(int i=0;i<cells.length;i++){
            var cell=cells[i];cell.setVisible(widths[i]>0);
            if(widths[i]==0)continue;
            cell.setBounds(x,y,widths[i],height);x+=widths[i]+12;
        }
    }
    final class Line {
        final JLabel name=label("",15,MUTED),time=label("",15,MINT);
        final JLabel location=label("",15,MUTED),grid=label("",15,MUTED),distance=label("",15,MUTED),duration=label("",15,MUTED);
        final JLabel[] cells={name,location,grid,distance,duration,time};
        Journal.Entry entry;
        Line(){
            var click=new MouseAdapter(){
                public void mouseClicked(MouseEvent e){
                    if(entry!=null&&SwingUtilities.isLeftMouseButton(e))desk.ui.radio.callerMenu(entry);
                }
            };
            for(var part:cells){
                part.putClientProperty("html.disable",true);
                part.addMouseListener(click);history.add(part);
                if(desk.settings!=null)desk.settings.resizeFonts(part);
            }
            for(int i=3;i<cells.length;i++)cells[i].setHorizontalAlignment(SwingConstants.RIGHT);
        }
        void field(JLabel cell,String value){
            cell.setToolTipText(value.isEmpty()?null:value);
            cell.setText(value.isEmpty()?"—":value);
        }
        void show(Journal.Entry item,int y,int height,int width,int[] widths){
            entry=item;
            String text=item==null?"No calls received yet":selected.contains(Field.NAME)?desk.ui.radio.display(item):desk.ui.radio.resolve(item);
            String utc="";
            if(item!=null)try{
                utc=UTC.format(Instant.ofEpochMilli(Long.parseLong(item.key().split("-",2)[0])))+" UTC";
            }catch(RuntimeException ignored){utc=item.time();}
            String full=item==null||!selected.contains(Field.DESTINATION)?text:text+"  ·  "+item.target();
            var fm=name.getFontMetrics(name.getFont());
            var tf=time.getFontMetrics(time.getFont());
            var cursor=Cursor.getPredefinedCursor(item==null?Cursor.DEFAULT_CURSOR:Cursor.HAND_CURSOR);
            for(var cell:cells)cell.setCursor(cursor);
            if(item!=null&&widths[1]+widths[2]+widths[3]+widths[4]>0){
                layoutCells(cells,widths,y,height);
                name.setText(fm.stringWidth(full)<=widths[0]?full:text);name.setToolTipText(full);
                time.setText(width<325&&utc.endsWith(" UTC")?utc.substring(0,5):utc);time.setToolTipText(utc);
                int seconds=item.seconds();
                field(duration,seconds>=60?seconds/60+"m "+seconds%60+"s":seconds+" s");
                if(widths[1]+widths[2]+widths[3]>0){
                    var face=desk.face;
                    String call=desk.ui.radio.resolve(item),value=face.gridFor(call);
                    boolean estimate=value.isEmpty();
                    if(estimate&&Contact.valid(call))value=face.grids.estimate(call);
                    String place=value.isEmpty()?face.grids.cityHint(call,item):face.grids.place(call,value,item);
                    String point=value.isEmpty()?CityIndex.projection(place):value;
                    field(location,place);
                    field(grid,value.isEmpty()?"":(estimate?"≈ ":"")+value);
                    String range=desk.homeGlobe.gridDistance(point);
                    field(distance,range);
                    if(value.isEmpty()&&!range.isEmpty())distance.setToolTipText("City estimate · "+place+" · "+range);
                }
                return;
            }
            for(int i=1;i<=4;i++)cells[i].setVisible(false);
            if(utc.endsWith(" UTC")&&(width<325||fm.stringWidth(full)+tf.stringWidth(utc)+12>width))
                utc=utc.substring(0,5);
            int stamp=widths[5]==0?0:Math.min(width/3,tf.stringWidth(utc)+2);
            int room=Math.max(0,width-stamp-(stamp==0?0:10));
            name.setText(fm.stringWidth(full)<=room?full:text);
            name.setToolTipText(full);time.setText(utc);
            time.setToolTipText(utc.isEmpty()?null:utc.length()==5?utc+" UTC":utc);
            name.setBounds(0,y,room,height);time.setBounds(width-stamp,y,stamp,height);
            name.setVisible(true);time.setVisible(stamp>0);
        }
    }
    void refresh(){
        if(lines.isEmpty())lines.add(new Line());
        var sample=lines.getFirst().name;
        int pitch=Math.max(26,sample.getFontMetrics(sample.getFont()).getHeight()+6);
        var rows=desk.ui.journal.rows;
        var widths=columns(history.getWidth(),sample.getFontMetrics(sample.getFont()));
        heads[0].setText(selected.contains(Field.DESTINATION)?"Caller · Destination":"Caller");
        int top=!rows.isEmpty()&&widths[1]+widths[2]+widths[3]+widths[4]>0&&history.getHeight()>=pitch*5?pitch:0;
        if(top>0)layoutCells(heads,widths,0,top);
        else for(var head:heads)head.setVisible(false);
        int capacity=Math.max(1,(history.getHeight()-top)/pitch);
        int n=Math.min(capacity,Math.max(1,rows.size()));
        while(lines.size()<n)lines.add(new Line());
        int height=Math.min((history.getHeight()-top)/capacity,pitch+4);
        for(int i=0;i<lines.size();i++){
            var line=lines.get(i);
            if(i<n)line.show(rows.isEmpty()?null:rows.get(i),top+i*height,height,history.getWidth(),widths);
            else{line.entry=null;for(var cell:line.cells)cell.setVisible(false);}
        }
    }
}
