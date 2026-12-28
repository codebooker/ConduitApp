package local.relay.voice;

import java.awt.*;
import java.awt.geom.*;
import javax.swing.*;
import com.github.weisj.jsvg.parser.SVGLoader;
import com.github.weisj.jsvg.attributes.ViewBox;
import static local.relay.voice.Conduit.*;

final class Skin {
    // Keep updating while minimized. Once the window is disposed, a running
    // Swing timer would retain its entire component tree and station profile.
    static void whileDisplayable(Component owner,javax.swing.Timer timer){
        owner.addHierarchyListener(e->{
            if((e.getChangeFlags()&java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED)==0)return;
            if(owner.isDisplayable())timer.start();else timer.stop();
        });
        if(owner.isDisplayable())timer.start();
    }
    static final Color CARD=new Color(0x132936),WHITE=new Color(0xeef7fa),EDGE=new Color(0x284251),SOFT=new Color(0x133d3a);
    static void theme(){
        UIManager.put("defaultFont",new Font("Segoe UI",Font.PLAIN,15));
        for(String key:new String[]{"Panel","TabbedPane","ScrollPane","Viewport","Table","List","TextArea","CheckBox","OptionPane","Slider","TableHeader"})
            UIManager.put(key+".background",CARD);
        for(String key:new String[]{"TextField","PasswordField","ComboBox","Spinner","FormattedTextField","TextPane"})
            UIManager.put(key+".background",new Color(0x0c1a25));
        for(String key:new String[]{"Label","TextField","PasswordField","ComboBox","Button","TabbedPane","CheckBox","TextArea","Table","List"})
            UIManager.put(key+".foreground",WHITE);
        for(String key:new String[]{"Button.background","Button.disabledBackground","TableHeader.background","TabbedPane.hoverColor"})UIManager.put(key,new Color(0x102c3c));
        for(String key:new String[]{"Button.borderColor","Button.disabledBorderColor","Component.borderColor","Component.disabledBorderColor","Table.gridColor","Separator.foreground","TabbedPane.contentAreaColor"})UIManager.put(key,EDGE);
        UIManager.put("Component.focusColor",MINT);UIManager.put("Component.focusWidth",0);
        UIManager.put("Component.focusedBorderColor",MINT);UIManager.put("Component.arc",16);
        UIManager.put("Button.arc",30);UIManager.put("Button.hoverBackground",new Color(0x1b4853));UIManager.put("Button.pressedBackground",SOFT);
        UIManager.put("CheckBox.icon.background",NAVY);UIManager.put("CheckBox.icon.borderColor",new Color(0x477184));
        UIManager.put("CheckBox.icon.disabledBackground",new Color(0x102331));UIManager.put("CheckBox.icon.disabledBorderColor",EDGE);
        UIManager.put("Slider.trackColor",new Color(0x254252));UIManager.put("Button.foreground",MINT);
        UIManager.put("ComboBox.buttonBackground",NAVY);UIManager.put("ComboBox.buttonArrowColor",MINT);
        UIManager.put("Button.disabledBackground",CARD);UIManager.put("Button.disabledText",new Color(0x93b5c3));UIManager.put("Button.margin",new Insets(8,14,8,14));
        UIManager.put("Button.disabledText",MUTED);
        UIManager.put("TabbedPane.underlineColor",MINT);UIManager.put("TabbedPane.tabHeight",46);
        UIManager.put("Table.selectionBackground",SOFT);UIManager.put("List.selectionBackground",SOFT);
        UIManager.put("Slider.trackValueColor",MINT);UIManager.put("Slider.thumbColor",MINT);
        UIManager.put("CheckBox.icon.selectedBackground",MINT);
        UIManager.put("CheckBox.icon.checkmarkColor",NAVY);
        UIManager.put("ScrollBar.thumbColor",EDGE);
    }
    static JPanel clear(LayoutManager layout){
        var p=new JPanel(layout);p.setOpaque(false);return p;
    }
    static JPanel card(int inset,boolean gradient){
        JPanel p=new JPanel(new BorderLayout(12,12)){
            protected void paintComponent(Graphics graphics){
                Graphics2D g=(Graphics2D)graphics.create();
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setPaint(gradient?new GradientPaint(0,0,new Color(0x1c3646),0,getHeight(),CARD):CARD);
                g.fillRoundRect(0,0,getWidth(),getHeight(),38,38);
                g.setColor(EDGE);g.drawRoundRect(0,0,getWidth()-1,getHeight()-1,38,38);g.dispose();
            }
        };
        p.setOpaque(false);p.setBorder(BorderFactory.createEmptyBorder(inset,inset,inset,inset));return p;
    }
    static JComponent logo(){
        var svg=new SVGLoader().load(Skin.class.getResource("/Conduit-logo-dark.svg"));
        var logo=new JComponent(){
            protected void paintComponent(Graphics g){
                svg.render(this,(Graphics2D)g,new ViewBox(0,(getHeight()-40)/2f,169,40));
            }
        };
        logo.setPreferredSize(new Dimension(172,48));return logo;
    }
    static JButton action(String name,Runnable task){
        JButton b=button(name,task);b.setForeground(MINT);b.setFont(new Font("Segoe UI",Font.BOLD,15));b.setFocusPainted(false);
        return b;
    }
    static JButton link(String name,Runnable task){
        var b=action(name,task);b.setBorderPainted(false);b.setContentAreaFilled(false);
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));return b;
    }
    static Icon glyph(int kind){
        return new Icon(){
            public int getIconWidth(){return 24;}
            public int getIconHeight(){return 24;}
            public void paintIcon(Component c,Graphics raw,int x,int y){
                Graphics2D g=(Graphics2D)raw.create();g.translate(x,y);g.setColor(c.getForeground());
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);
                g.setStroke(new BasicStroke(1.8f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
                Path2D path=new Path2D.Double();
                switch(kind){
                    case 0->{
                        path.moveTo(2,11);path.lineTo(12,2.5);path.lineTo(22,11);path.moveTo(4.5,9);
                        for(double[] point:new double[][]{{4.5,21},{10,21},{10,14},{14,14},{14,21},{19.5,21},{19.5,9}})path.lineTo(point[0],point[1]);
                    }
                    case 1->{
                        for(int i=0;i<10;i++){
                            double a=i*Math.PI/5-Math.PI/2,r=i%2==0?10.5:5.4;
                            if(i==0)path.moveTo(12,2);else path.lineTo(12+Math.cos(a)*r,12.5+Math.sin(a)*r);
                        }
                        path.closePath();
                    }
                    case 2->{g.drawRoundRect(4,3,16,18,4,4);g.drawLine(8,3,8,21);g.drawLine(11,8,17,8);g.drawLine(11,12,15,12);}
                    case 3->{for(int i=0;i<3;i++){
                        int a=i==1?16:8,b=5+7*i;
                        g.drawLine(2,b,a-3,b);g.drawLine(a+3,b,22,b);g.draw(new Ellipse2D.Double(a-2.5,b-2.5,5,5));
                    }}
                    case 4->{g.drawOval(5,5,14,14);g.drawLine(13,11,17,7);
                        for(int i=-6;i<=6;i+=2){
                            double a=i*Math.PI/8,b=Math.sin(a),d=-Math.cos(a);
                            g.draw(new Line2D.Double(12+11*b,12+11*d,12+9*b,12+9*d));
                        }
                    }
                    case 5->{g.drawRoundRect(9,2,6,13,6,6);g.drawArc(5,5,14,14,180,180);g.drawLine(12,19,12,22);}
                    case 6->{g.drawOval(3,3,18,18);g.drawOval(8,3,8,18);g.drawLine(3,12,21,12);}
                    case 7->{g.drawRoundRect(2,4,20,16,4,4);g.drawLine(9,4,9,20);g.drawLine(15,4,15,20);}
                }
                g.draw(path);g.dispose();
            }
        };
    }
}
