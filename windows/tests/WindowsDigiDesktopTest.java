package local.relay.voice;

import java.awt.*;
import java.util.UUID;
import java.util.concurrent.*;
import javax.swing.*;
import static local.relay.voice.ParityAuditTest.find;

/** Disposable profile, no clipboard, screenshots or remote service. */
public final class WindowsDigiDesktopTest {
    static Conduit app;
    static void ui(Runnable action)throws Exception{
        SwingUtilities.invokeAndWait(action);
        SwingUtilities.invokeAndWait(()->{});
    }
    static void layout(int scale)throws Exception{
        ui(()->{
            app.desk.showPage(3);var settings=app.desk.settings;
            settings.select("Settings");
            find(settings,JComboBox.class).stream().filter(b->b.getItemCount()==3&&"Compact".equals(b.getItemAt(0)))
                .findFirst().orElseThrow().setSelectedIndex(scale);
            settings.searchSettings.setText("DigiQSL");
            ((JButton)settings.matches.getComponent(0)).doClick(0);app.validate();
        });
        ui(()->{
            var panel=app.books.digi;
            assert panel.connect.isShowing()&&panel.connect.getVisibleRect().height>0;
            for(var c:panel.connect.getParent().getComponents())
                assert c.getWidth()>=c.getPreferredSize().width:c.getWidth()+" vs "+c.getPreferredSize();
            app.desk.showPage(2);app.tabs.setSelectedComponent(app.contacts);app.validate();
        });
        ui(()->{
            var book=app.contacts;app.validate();
            assert book.table.getColumnCount()==9;
            var rect=book.table.getCellRect(0,8,true);
            book.table.scrollRectToVisible(rect);
            assert book.table.getVisibleRect().contains(rect):book.table.getVisibleRect()+" vs "+rect;
            for(var c:book.sendDigi.getParent().getComponents()){
                assert c.isShowing()&&c.getWidth()>=c.getPreferredSize().width:((JButton)c).getText();
                assert ((JButton)c).getVisibleRect().height==c.getHeight():((JButton)c).getText();
            }
            System.out.println("PASS DigiQSL settings, toolbar and status at 980x680, size "+scale);
        });
    }
    static void timedQr()throws Exception{
        var done=new CountDownLatch(1);
        var start=new java.util.concurrent.atomic.AtomicLong();
        var error=new java.util.concurrent.atomic.AtomicReference<Throwable>();
        SwingUtilities.invokeLater(()->{
            var poll=new Timer(100,null);
            poll.addActionListener(e->{
                for(Window w:Window.getWindows())if(w instanceof JDialog d&&d.isShowing()){
                    try{
                        if(d.getTitle().equals("DigiQSL")){
                            var f=find(d,JPasswordField.class).getFirst();
                            assert f.echoCharIsSet();
                            f.setText(UUID.randomUUID().toString());
                            find(d,JOptionPane.class).getFirst().setValue(JOptionPane.OK_OPTION);
                        }else if(d.getTitle().startsWith("Private DigiQSL")){
                            assert find(d,JLabel.class).stream().anyMatch(l->l.getIcon()!=null&&l.getIcon().getIconWidth()==390);
                            start.compareAndSet(0,System.nanoTime());poll.stop();
                        }
                    }catch(Throwable ex){error.set(ex);d.dispose();poll.stop();}
                }
            });
            poll.start();app.books.digi.prompt(true);poll.stop();done.countDown();
        });
        if(!done.await(70,TimeUnit.SECONDS))throw new AssertionError("QR timeout");
        if(error.get()!=null)throw new AssertionError(error.get());
        long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start.get());
        assert elapsed>58500&&elapsed<65000:elapsed;
        System.out.println("PASS masked synthetic token and automatic QR dismissal after "+elapsed+" ms");
    }
    public static void main(String[] args){
        if(!Boolean.getBoolean("conduit.layoutTest")||!WindowsDigiDesktopTest.class.desiredAssertionStatus())throw new AssertionError();
        try{
            ui(()->{
                com.formdev.flatlaf.FlatDarkLaf.setup();Skin.theme();
                try{app=new Conduit();}catch(Exception e){throw new RuntimeException(e);}
                app.station.call.setText("N0ABC");
                app.contacts.list.add(LogbookTest.row("K2ABC",1700000000000L));app.contacts.refresh();
                app.setSize(980,680);app.setLocation(-5000,-5000);app.setVisible(true);
            });
            for(int size=0;size<3;size++)layout(size);
            if(args.length>0)timedQr();
            ui(app::dispose);Conduit.profile.removeNode();System.exit(0);
        }catch(Throwable error){error.printStackTrace();System.exit(1);}
    }
}
