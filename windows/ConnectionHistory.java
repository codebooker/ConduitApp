package local.relay.voice;

import java.awt.*;
import java.awt.event.KeyEvent;
import javax.swing.*;

/** Follow route and playback recovery while Home remains available for cancellation. */
final class ConnectionHistory extends JDialog {
    private final Conduit app;
    final JLabel state=Conduit.label("",17,Conduit.MINT);
    final JTextArea details=new JTextArea();
    final Timer timer=new Timer(500,e->refresh());
    final JButton review=Conduit.button("",this::reviewFailure);
    private Conduit.LoginFailure displayed;
    void reviewFailure(){
        if(displayed==null||displayed!=app.failedLogin||app.session!=null)return;
        var selected=displayed;
        dispose();
        if(selected.tune())app.desk.direct(selected);
        else{
            app.desk.settings.station(selected.mode());
            if(selected.parrot()){
                app.station.direct.setSelected(false);
                app.station.target.setText("PARROT");
            }else app.selectDestination(selected.destination(),selected.mode());
            app.desk.showPage(3);
        }
    }

    ConnectionHistory(Conduit app){
        super(app,"Connection history",false);
        this.app=app;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        var body=Conduit.panel(14);
        body.add(state,BorderLayout.NORTH);
        details.setEditable(false);
        details.setLineWrap(true);
        details.setWrapStyleWord(true);
        details.setMargin(new Insets(10,10,10,10));
        details.getAccessibleContext().setAccessibleName("Connection details and recent events");
        var scroll=new JScrollPane(details,ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
            ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.getVerticalScrollBar().setUnitIncrement(20);
        scroll.setBorder(null);
        body.add(scroll);
        var footer=new JPanel(new BorderLayout(8,0));
        footer.add(review);
        footer.add(Conduit.button("Close",this::dispose),BorderLayout.EAST);
        body.add(footer,BorderLayout.SOUTH);
        setContentPane(body);
        getRootPane().registerKeyboardAction(e->escape(),KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),
            JComponent.WHEN_IN_FOCUSED_WINDOW);
        setMinimumSize(new Dimension(340,250));
        setSize(610,450);
        setLocationRelativeTo(app);
        Skin.whileDisplayable(this,timer);
    }
    void escape(){
        if(app.session!=null&&app.session.transmitting)app.endPtt();
        else dispose();
    }
    private String status(Session s){
        if(app.recovery!=null){
            if(app.waitingForNode())return "Closing node registration";
            if(app.waitingForRoute)return "Waiting for network";
            int seconds=app.retrySeconds(System.nanoTime());
            return seconds==0?"Checking route":"Retry in "+seconds+" s";
        }
        if(s==null)return "Offline";
        if(s.manual)return "Disconnecting";
        if(s.transmitting)return s.openingMic()?"Opening mic · Esc to stop":"Transmitting · Esc to stop";
        if(s.switching!=0)return "Changing destination";
        if(!s.online)return "Connecting";
        if(s.routeMissing)return s.routeWarning();
        if(s.waitingForPeer)return "Checking route";
        if(s.playback.missing)return "Connected · Retrying audio";
        if(s.playback.changing())return "Connected · Changing output";
        return s.listen||s.silent||s.link.listenOnly?"Connected · Listen only":"Connected";
    }
    void refresh(){
        var s=app.session;
        String route=s==null?"Offline":s.mode.label+" · "+s.link.target();
        if(s!=null&&s.link.el!=null)route+=s.link.el.proxy?" · Proxy":" · Direct";
        state.setText(status(s));
        displayed=s==null?app.failedLogin:null;
        review.setVisible(displayed!=null);
        if(displayed!=null)review.setText(displayed.tune()?"Direct Tune":displayed.mode().label.replace(" DMR","")+" settings");
        // Let the operator finish copying an event while the status above keeps updating.
        if(details.getSelectionStart()!=details.getSelectionEnd())return;
        String warning=s!=null&&s.online?s.speakerWarning():"";
        String text="Route    "+route+"\nOutput    "+app.outputs.getSelectedItem()+
            (warning.isEmpty()?"":"\nAudio    "+warning)+"\nLast failure    "+app.lastFailure+
            "\n\nRecent events  ·  Local time\n\n"+(app.history.isEmpty()?"No events yet":String.join("\n\n",app.history));
        if(!text.equals(details.getText())){
            details.setText(text);
            details.setCaretPosition(0);
        }
    }
}
