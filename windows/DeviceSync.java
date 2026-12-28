package local.relay.voice;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import javax.swing.*;
import static local.relay.voice.Conduit.*;

final class DeviceSync extends JDialog {
    record Adapter(InetAddress ip,int bits,String name){
        public String toString(){return ip.getHostAddress()+"  ·  "+name;}
        boolean local(InetAddress peer){
            if(!(peer instanceof Inet4Address)||!peer.isSiteLocalAddress()||ip.equals(peer))return false;
            int diff=java.nio.ByteBuffer.wrap(ip.getAddress()).getInt()^java.nio.ByteBuffer.wrap(peer.getAddress()).getInt();
            return (diff>>>(32-bits))==0;
        }
    }
    final Conduit app;
    final LocalExchange link=new LocalExchange();
    final CountDownLatch approved=new CountDownLatch(1);
    final javax.swing.Timer expiry=new javax.swing.Timer(120000,e->end("Code expired. Start again for a new code."));
    final JPanel body=panel(20),buttons=new JPanel(new FlowLayout(FlowLayout.CENTER,10,0));
    final JLabel title=label("Device sync",22,MINT);
    final JTextArea note=new JTextArea();
    volatile boolean stopped;
    String call;
    DeviceCopy.ExportKeys selected;
    static void open(Conduit app){
        if(app.session!=null||app.desk.check.busy){app.status("Disconnect and stop the voice check before syncing.");return;}
        try{new DeviceSync(app).setVisible(true);}catch(Exception ex){app.error(ex);}
    }
    DeviceSync(Conduit app)throws Exception{
        super(app,"Device sync",true);this.app=app;
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setContentPane(body);setResizable(false);
        var top=new JPanel(new BorderLayout(0,12));
        note.setOpaque(false);note.setLineWrap(true);note.setWrapStyleWord(true);note.setEditable(false);
        note.setRows(4);note.setColumns(38);note.setFont(new Font("Segoe UI",Font.PLAIN,15));
        top.add(title,BorderLayout.NORTH);top.add(note);body.add(top,BorderLayout.NORTH);
        body.add(buttons,BorderLayout.SOUTH);
        var network=new JComboBox<Adapter>();
        for(var nic:Collections.list(NetworkInterface.getNetworkInterfaces())){
            if(!nic.isUp()||nic.isLoopback()||nic.isPointToPoint())continue;
            for(var a:nic.getInterfaceAddresses()){
                var ip=a.getAddress();int bits=a.getNetworkPrefixLength();
                if(ip instanceof Inet4Address&&ip.isSiteLocalAddress()&&bits>0&&bits<=32)
                    network.addItem(new Adapter(ip,bits,nic.getName()));
            }
        }
        if(network.getItemCount()==0)throw new IOException("Connect to a private Wi-Fi or Ethernet network first.");
        var station=new JTextField(Contacts.upper(app.station.call),10);
        var form=new JPanel(new GridLayout(0,1,0,8));
        form.add(new JLabel("Your call sign on both devices"));form.add(station);
        form.add(new JLabel("PC address on the phone’s local network"));form.add(network);
        var box=new JPanel(new BorderLayout());box.add(form,BorderLayout.NORTH);body.add(box);
        var scope=new JTextArea("Only BrandMeister supports radio password transfer. Other DMR, EchoLink, AllStarLink and IAX logins stay local. Hardware pairing, permissions and per-mode settings stay on this PC.");
        scope.setOpaque(false);scope.setEditable(false);scope.setLineWrap(true);scope.setWrapStyleWord(true);
        scope.setColumns(36);scope.setForeground(MUTED);scope.setBorder(BorderFactory.createEmptyBorder(14,0,0,0));
        box.add(scope);
        note.setText("Use the same private network. Scan the PC code in Conduit on your phone. You can include your BrandMeister hotspot password and QRZ and WRL keys in either direction.");
        for(boolean send:new boolean[]{false,true})buttons.add(button(send?"Send to phone":"Receive from phone",()->{
            call=SetupStep.call(station.getText());
            String existing=Contacts.upper(app.station.call);
            if(call.isEmpty()||!existing.isEmpty()&&!call.equals(existing)){
                note.setText("Enter the same call sign as your phone and Station. To change profiles, update Station first.");return;
            }
            try{
                byte[] payload=send?DeviceCopy.capture(app,call).encode():null;
                begin((Adapter)network.getSelectedItem(),send,payload);
            }catch(Exception ex){note.setText("Check your call sign, IDs, contacts and favorites. Save at least one favorite to send.");}
        }));
        buttons.add(button("Cancel",this::dispose));
        pack();setSize(Math.max(540,getWidth()),Math.max(570,getHeight()));setLocationRelativeTo(app);
        getRootPane().registerKeyboardAction(e->dispose(),KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE,0),JComponent.WHEN_IN_FOCUSED_WINDOW);
    }
    static BufferedImage qr(String code)throws Exception{
        var bits=new QRCodeWriter().encode(code,BarcodeFormat.QR_CODE,300,300);
        var image=new BufferedImage(300,300,BufferedImage.TYPE_INT_RGB);
        for(int y=0;y<300;y++)for(int x=0;x<300;x++)image.setRGB(x,y,bits.get(x,y)?0:0xffffff);
        return image;
    }
    static String code(LocalExchange.Ticket t,SetupChannel channel,String call,boolean sender){
        return t.code().replace("CONDUIT1:",sender?"CONDUIT2:":"CONDUIT3:")+":"+channel.fingerprint()+":"+call;
    }
    void page(String heading,String text,JComponent center,String action,Runnable run){
        title.setText(heading);note.setText(text);
        var layout=(BorderLayout)body.getLayout();
        body.remove(layout.getLayoutComponent(BorderLayout.CENTER));body.add(center);
        buttons.removeAll();
        if(action!=null)buttons.add(button(action,run));
        buttons.add(button(stopped?"Close":"Cancel",this::dispose));
        body.revalidate();body.repaint();
    }
    void later(Runnable action){SwingUtilities.invokeLater(()->{if(!stopped)action.run();});}
    String savedBm(){
        try{
            var s=app.station.current==QuickTune.Mode.BRANDMEISTER?app.station:new Station(QuickTune.Mode.BRANDMEISTER);
            if(call.equals(Contacts.upper(s.call))&&DeviceCopy.master(s.host.getText().trim())&&s.savedLogin())return s.binding();
        }catch(Exception unavailable){return "";}
        return "";
    }
    void begin(Adapter network,boolean sender,byte[] payload){
        page("Preparing code","Keep both devices on this network.",new JLabel(),null,null);
        expiry.setRepeats(false);expiry.start();
        Thread.ofVirtual().start(()->{
            try(link){
                var channel=new SetupChannel(null);
                var ticket=link.listen(network.ip());
                var image=qr(code(ticket,channel,call,sender));
                later(()->page("Scan with your phone  ·  "+call,
                    "In Device sync, choose "+(sender?"Receive from another device":"Send to Mac or Windows")+
                    ". Scan this private code within two minutes. Keep it out of screenshots and screen shares.",
                    new JLabel(new ImageIcon(image)),null,null));
                try(var socket=link.acceptPeer()){
                    if(!network.local(socket.getInetAddress()))throw new IOException();
                    byte[] received=channel.move(socket,true,sender,ticket.secret,call,digits->{
                        later(()->{
                            var number=label(digits,46,MINT);number.setHorizontalAlignment(SwingConstants.CENTER);
                            var choices=new JPanel(new GridLayout(0,1,0,5));choices.add(number);
                            String binding=sender?savedBm():"";
                            var bm=new JCheckBox("Include BrandMeister hotspot password");
                            if(!binding.isEmpty())choices.add(bm);
                            var q=new JCheckBox("Include QRZ key");
                            var w=new JCheckBox("Include WRL key and selected logbook");
                            var books=app.books;
                            if(sender&&call.equals(books.call)){
                                if(Vault.has(books.slot(false)))choices.add(q);
                                if(Vault.has(books.slot(true))&&!books.bookId().isEmpty())choices.add(w);
                            }
                            page("Compare both screens",sender?"Match all six digits. Only include BrandMeister with an updated phone. Android may replace favorites and settings. Adding WRL can enable automatic sync on the phone.":"Approve on your phone only if the six digits match. You can review the setup here before saving.",
                                choices,sender?"Numbers match · Send":null,()->{
                                    selected=new DeviceCopy.ExportKeys(call,q.isSelected(),w.isSelected()?books.bookId():"",
                                        w.isSelected()?books.prefs.get("name","WRL logbook"):"",bm.isSelected()?binding:"");
                                    page("Sending setup","Keep both devices open.",new JLabel(),null,null);approved.countDown();
                                });
                        });
                        if(sender&&!approved.await(80,TimeUnit.SECONDS)||stopped)throw new IOException();
                    },()->selected.pack(payload));
                    if(sender)later(()->end("Setup sent. Review and finish on the phone."));
                    else{
                        try{
                            var copy=DeviceCopy.decode(received,call);
                            later(()->review(copy));
                        }finally{Arrays.fill(received,(byte)0);}
                    }
                }
            }catch(Exception ex){later(()->end("Transfer stopped. Check the call sign, network address and private firewall access. Try a fresh code."));}
            finally{if(payload!=null)Arrays.fill(payload,(byte)0);}
        });
    }
    void review(DeviceCopy c){
        expiry.stop();int before=c.contacts.size();c.mergePlan(app.contacts);
        var summary=new JPanel(new GridLayout(0,1,0,5));
        for(String text:new String[]{c.contacts.size()+" new contacts  ·  "+(before-c.contacts.size())+" already here",
            c.grids.size()+" saved grids  ·  "+c.estimates.size()+" estimates",
            c.favorites.size()+" incoming favorites  ·  "+c.names.size()+" preferred names","DMR / P25 ID   "+(c.dmr==0?"—":c.dmr),
            "NXDN ID   "+(c.nxdn==0?"—":c.nxdn),"Home grid   "+(c.home.isEmpty()?"—":c.home)})
            summary.add(label(text,16,MINT));
        var bm=new JCheckBox("Save BrandMeister hotspot password",true);
        if(c.bm!=null){
            var server=new JTextField("BrandMeister   "+c.bmHost);
            server.setEditable(false);server.setCaretPosition(0);
            summary.add(server);
            summary.add(c.canSaveBm(app.station)?bm:new JLabel("Keeping existing BrandMeister login or different ID"));
        }
        var q=new JCheckBox("Save QRZ key · Send on Log caller starts off");
        var w=new JCheckBox("Save WRL logbook · Sending starts off");
        w.setToolTipText(c.bookName);
        if(c.qrz!=null)summary.add(Vault.has("qrz."+call)?new JLabel("QRZ · Keep existing key"):q);
        if(c.wrl!=null)summary.add(Vault.has("wrl."+call)?new JLabel("WRL · Keep existing logbook"):w);
        if(c.qrz==null&&c.wrl==null)summary.add(new JLabel("Phone sent no logbook keys"));
        var tune=new JCheckBox("Select incoming favorite · "+QuickTune.preview(c.selected));
        tune.setToolTipText("Switch destinations without connecting. Leave unchecked to keep your current selection.");
        summary.add(tune);
        summary.add(new JLabel("Keep local per-mode settings and logbook automation"));
        var review=new JScrollPane(summary,JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        review.setBorder(null);review.getVerticalScrollBar().setUnitIncrement(20);
        page("Review setup  ·  "+call,"Add missing contacts, favorites and locations. Keep saved grids, IDs and keys. New logbook keys start with uploads off. Listen only stays "+(app.station.listen.isSelected()?"on.":"off."),
            review,"Finish transfer",()->{
                try{if(app.station.call.getText().isBlank())app.station.call.setText(call);c.mergePlan(app.contacts);c.apply(app);
                    if(bm.getParent()!=null&&bm.isSelected())c.saveBm(app.station);
                    c.saveKeys(app.books,q.isSelected(),w.isSelected());
                    if(tune.isSelected()){app.tune(c.selected);app.station.save();}
                    end("Setup saved. Review your station and logbook settings before connecting.");}
                catch(Exception ex){end("Could not finish saving. Review your contacts and settings before retrying.");}
            });
    }
    void stop(){stopped=true;expiry.stop();link.close();approved.countDown();}
    void end(String message){stop();page("Device sync",message,new JLabel(),null,null);}
    @Override public void dispose(){stop();super.dispose();}
}
