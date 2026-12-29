package local.relay.voice;

import java.awt.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.prefs.Preferences;
import javax.swing.*;
import static local.relay.voice.QuickTune.Mode.*;

final class Station extends JPanel implements Scrollable {
    public Dimension getPreferredScrollableViewportSize(){return getPreferredSize();}
    public int getScrollableUnitIncrement(Rectangle r,int o,int d){return 18;}
    public int getScrollableBlockIncrement(Rectangle r,int o,int d){return 120;}
    public boolean getScrollableTracksViewportWidth(){return true;}
    public boolean getScrollableTracksViewportHeight(){return false;}
    final Preferences prefs=Conduit.profile;
    final JComboBox<String> mode=new JComboBox<>();
    final JComboBox<BrandMeisterMaster> masters=new JComboBox<>(BrandMeisterMaster.options);
    private boolean syncingMaster;
    final JTextField call=new JTextField(prefs.get("call","")),target=new JTextField(),id=new JTextField(),
        host=new JTextField(),suffix=new JTextField(),user=new JTextField(),extension=new JTextField(),context=new JTextField();
    final JPasswordField secret=new JPasswordField(),proxySecret=new JPasswordField();
    final JComboBox<EchoRoute.Mode> route=new JComboBox<>(EchoRoute.Mode.values());
    final JCheckBox direct=new JCheckBox("Private DMR contact"),listen=new JCheckBox("Listen only",prefs.getBoolean("listenOnly",true));
    final JButton connect=new JButton("Connect"),favorite=new JButton("Save favorite");
    final JLabel hint=new JLabel();
    final JButton remember=new JButton("Save login"),forget=new JButton("Forget login");
    final JPanel credentials=new JPanel(new GridLayout(1,2,6,0));
    String accountSlot(){
        return "radio."+current.name()+"."+Contacts.upper(call).replace('/','_');
    }
    String binding(){
        return String.join("\n",current.name(),Contacts.upper(call),host.getText().trim(),id.getText().trim(),
            suffix.getText().trim(),user.getText(),extension.getText(),context.getText(),route.getSelectedItem().toString());
    }
    boolean savedLogin(){
        return Contact.valid(Contacts.upper(call))&&Vault.has(accountSlot())&&
            binding().equals(prefs.node("bindings").get(accountSlot(),""));
    }
    void storeLogin(){storeLogin(true);}
    boolean storeLogin(boolean saveSelection){
        try{
            if(!Contact.valid(Contacts.upper(call))||secret.getDocument().getLength()==0)
                throw new IllegalArgumentException("Enter a call sign and password first.");
            String slot=accountSlot();
            String value=new org.json.JSONObject().put("for",binding()).put("secret",new String(secret.getPassword())).toString();
            Vault.save(slot,value);prefs.node("bindings").put(slot,binding());save(saveSelection);secret.setText("");loginHint();
            JOptionPane.showMessageDialog(this,"Saved for this station and server using Mac Keychain protection.");
            return true;
        }catch(Exception ex){JOptionPane.showMessageDialog(this,Session.message(ex));return false;}
    }
    void loginHint(){
        boolean saved=savedLogin();secret.putClientProperty("JTextField.placeholderText",saved?"Saved · leave blank to use":"Session only");
        forget.setEnabled(call.isEnabled()&&Contact.valid(Contacts.upper(call))&&Vault.has(accountSlot()));
    }
    final JPanel fields=new JPanel(new GridBagLayout());
    QuickTune.Mode current;
    final M17Hosts hosts;
    Station()throws Exception{this(null);}
    Station(QuickTune.Mode initial)throws Exception{
        super(new BorderLayout(0,12));
        hosts=new M17Hosts(getClass().getResourceAsStream("/m17.tsv"));
        for(var m:QuickTune.Mode.values())mode.addItem(m.label);
        mode.setSelectedIndex(initial!=null?initial.ordinal():Conduit.savedChoice(prefs,"lastNetwork",mode.getItemCount(),0));
        mode.addActionListener(e->change());
        route.addActionListener(e->layoutFields());
        hints();
        forget.setMargin(new Insets(6,4,6,4));remember.setMargin(new Insets(6,4,6,4));
        credentials.add(remember);credentials.add(forget);
        remember.addActionListener(e->storeLogin());
        forget.addActionListener(e->{
            if(JOptionPane.showConfirmDialog(this,"Forget the saved "+current.label+" login for "+Contacts.upper(call)+"?","Forget login",JOptionPane.YES_NO_OPTION)!=0)return;
            Vault.forget(accountSlot());prefs.node("bindings").remove(accountSlot());secret.setText("");loginHint();
        });
        JPanel body=new JPanel(new BorderLayout(0,8)){
            public Dimension getPreferredSize(){var d=super.getPreferredSize();d.width=160;return d;}
        };
        body.add(fields,BorderLayout.NORTH);
        var below=new JPanel(new BorderLayout(0,5));below.add(hint,BorderLayout.NORTH);listen.addItemListener(e->{if(!Boolean.getBoolean("conduit.layoutTest"))prefs.putBoolean("listenOnly",listen.isSelected());});body.add(below);
        JPanel buttons=new JPanel(new GridLayout(1,2,8,0));
        buttons.add(favorite);buttons.add(connect);
        favorite.setForeground(Conduit.MINT);favorite.setBackground(new Color(0x0c202e));favorite.setFont(new Font("Helvetica Neue",Font.BOLD,15));
        connect.setBackground(Conduit.MINT);connect.setForeground(Conduit.NAVY);
        connect.setFont(connect.getFont().deriveFont(Font.BOLD,16f));
        add(buttons,BorderLayout.SOUTH);
        JScrollPane formScroll=new JScrollPane(body,JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        formScroll.setBorder(null);formScroll.getVerticalScrollBar().setUnitIncrement(16);add(formScroll);
        masters.setMaximumRowCount(12);
        masters.addActionListener(e->{
            if(syncingMaster||current!=BRANDMEISTER||!masters.isEnabled())return;
            var choice=(BrandMeisterMaster)masters.getSelectedItem();
            if(choice==BrandMeisterMaster.find(host.getText()))return;
            host.setText(choice.host());
            if(choice==BrandMeisterMaster.CUSTOM)host.requestFocusInWindow();
        });
        Conduit.watch(host,()->{
            if(current!=BRANDMEISTER)return;
            secret.setText("");
            syncMaster();
        });
        change();
        for(var field:new JTextField[]{call,host,id,user,suffix,extension,context})Conduit.watch(field,this::loginHint);
    }
    void hints(){
        hint.setForeground(Conduit.MUTED);
        call.putClientProperty("JTextField.placeholderText","Your call sign");
        target.putClientProperty("JTextField.placeholderText","Destination");
        secret.putClientProperty("JTextField.placeholderText","Session only");
    }
    void row(String text,JComponent value){
        GridBagConstraints c=new GridBagConstraints();
        c.gridy=fields.getComponentCount()/2;c.gridx=0;c.anchor=GridBagConstraints.WEST;c.insets=new Insets(3,0,4,8);
        var caption=new JLabel(text);caption.setLabelFor(value);fields.add(caption,c);
        c.gridx=1;c.weightx=1;c.fill=GridBagConstraints.HORIZONTAL;c.insets.right=0;
        value.setMinimumSize(new Dimension(40,32));fields.add(value,c);
    }
    void save(){save(true);}
    private void save(boolean saveSelection){
        prefs.put("call",call.getText().trim().toUpperCase(Locale.ROOT));
        if(saveSelection)prefs.putInt("lastNetwork",current.ordinal());
        var p=prefs.node(current.name());
        p.put("target",target.getText().trim());
        p.put("host",host.getText().trim());
        p.put("id",id.getText().trim());p.put("suffix",suffix.getText().trim());
        p.put("user",user.getText());p.put("extension",extension.getText());p.put("context",context.getText());
        p.putBoolean("direct",direct.isSelected());p.putInt("route",route.getSelectedIndex());
    }
    void change(){
        if(current!=null&&!Boolean.getBoolean("conduit.layoutTest"))save();
        current=QuickTune.Mode.values()[mode.getSelectedIndex()];
        var p=prefs.node(current.name());
        target.setText(p.get("target",switch(current){case BRANDMEISTER->"91";case DSTAR->"REF030 C";case M17->"M17-M17 C";default->"";}));
        host.setText(p.get("host",current==BRANDMEISTER?"3102.master.brandmeister.network":current.network!=null?current.network.defaultHost:""));
        suffix.setText(p.get("suffix","01"));id.setText(p.get("id",""));
        user.setText(p.get("user",""));extension.setText(p.get("extension","s"));context.setText(p.get("context","radio-secure"));
        direct.setSelected(p.getBoolean("direct",false));route.setSelectedIndex(Conduit.savedChoice(p,"route",route.getItemCount(),0));
        secret.setText("");proxySecret.setText("");
        layoutFields();
    }
    void syncMaster(){
        syncingMaster=true;
        try{
            var selected=BrandMeisterMaster.find(host.getText());
            masters.setSelectedItem(selected);
            host.setEditable(current!=BRANDMEISTER||selected==BrandMeisterMaster.CUSTOM);
        }finally{syncingMaster=false;}
    }
    void layoutFields(){
        fields.removeAll();
        row("Network",mode);row("Call sign",call);row("Destination",target);
        boolean dmr=current==BRANDMEISTER||current.network!=null;
        if(dmr||current==P25||current==NXDN||current==NODE)
            row(current==NODE?"Assigned node":current==NXDN?"NXDN ID (optional)":current==P25?"P25 radio ID":"DMR ID",id);
        syncMaster();
        if(current==BRANDMEISTER){row("",direct);row("Master server",masters);}
        if(current.network!=null)row("Hotspot suffix",suffix);
        if(dmr||current==IAX)row(current==BRANDMEISTER?"Hostname":"Server / port",host);
        if(current==IAX){row("Username",user);row("Extension",extension);row("Context",context);}
        if(current==ECHOLINK)row("Connection",route);
        if(dmr||current==ASL||current==NODE||current==IAX||current==ECHOLINK)row(current==ASL?"Portal password":current==NODE?"Node password":current==BRANDMEISTER?"Hotspot password":"Password",secret);
        if(secret.getParent()==fields){row("Keychain",credentials);loginHint();}
        if(current==ECHOLINK&&route.getSelectedIndex()!=0){row("Proxy server",host);row("Proxy password",proxySecret);}
        hint.setText("<html><body style='width:210px'>"+(current==BRANDMEISTER?"Enter a talkgroup such as 91, or PARROT for private echo.":current==IAX?"Enter the numeric node and IAX server with optional port.":current.hint)+"</body></html>");
        revalidate();repaint();
    }
    static byte[] bytes(JPasswordField field){
        char[] chars=field.getPassword();
        try{return new String(chars).getBytes(StandardCharsets.UTF_8);}finally{Arrays.fill(chars,'\0');}
    }
    boolean parrot(){return current==BRANDMEISTER&&!direct.isSelected()&&target.getText().trim().equalsIgnoreCase("PARROT");}
    int destination(){
        String value=target.getText().trim();
        if(parrot())return 9990;
        if(current==BRANDMEISTER&&direct.isSelected()){
            if(!value.matches("[1-9][0-9]{6}"))throw new IllegalArgumentException("Enter a seven-digit contact ID");
            return Destination.PRIVATE+Integer.parseInt(value);
        }
        int d=QuickTune.parse(value,current);
        if(d==0)throw new IllegalArgumentException(current.hint);
        return d;
    }
    Master create(Session s)throws Exception{return create(s,destination(),parrot());}
    Master create(Session s,int d,boolean echo)throws Exception{
        String c=call.getText().trim().toUpperCase(Locale.ROOT),server=host.getText().trim(),number=id.getText().trim();
        if(!c.matches("(?=.*[A-Z])(?=.*[0-9])[A-Z0-9/]{3,8}"))throw new IllegalArgumentException("Check your licensed call sign");
        byte[] password=bytes(secret),proxy=bytes(proxySecret);
        try{
            if(password.length==0&&savedLogin()){
                var stored=new org.json.JSONObject(Vault.get(accountSlot()));
                if(!binding().equals(stored.getString("for")))throw new IllegalArgumentException("Check the saved account.");
                password=stored.getString("secret").getBytes(StandardCharsets.UTF_8);
            }
            if((current==NODE||current==ASL||current==IAX)&&password.length==0)throw new IllegalArgumentException("Enter the account password");
            switch(current){
                case DSTAR:return guarded(new Master(c,Destination.ref(d),Destination.module(d),Destination.host(d),Destination.port(d),s));
                case M17:
                    char module=Destination.module(d);
                    return guarded(new Master(c,hosts.lookup(Destination.ref(d),module),module,s,d==Destination.M17_ECHO));
                case YSF:return guarded(new Master(c,d,s));
                case NXDN:
                    int nx=number.isEmpty()?0:Integer.parseInt(number);
                    if(nx<0||nx>65535)throw new IllegalArgumentException("Check NXDN ID");
                    return guarded(new Master(c,nx,d,s));
                case P25:
                    if(!number.matches("[1-9][0-9]{6}"))throw new IllegalArgumentException("Enter a seven-digit radio ID");
                    return guarded(new Master(c,Integer.parseInt(number),d,s));
                case ASL:case NODE:case IAX:{
                    var path=new MacPath.Dial();
                    IaxNode node=current==ASL?new IaxNode(d,new AslPortal(password,path)):
                        current==NODE?new IaxNode(d,new NodeRegistry(number,password,path)):
                        new IaxNode(d,server,user.getText().trim(),extension.getText().trim(),context.getText().trim());
                    var client=new Master(c,node,current==IAX?password:null,s);
                    client.iax.currentNetwork=path;
                    return client;
                }
                case ECHOLINK:
                    try(var account=new EchoAccount((EchoRoute.Mode)route.getSelectedItem(),server,password,proxy)){
                        byte[] profile=account.encode();
                        try{
                            var client=new Master(c,d,profile,s);
                            client.el.currentNetwork=new MacPath.Dial();
                            return client;
                        }finally{Arrays.fill(profile,(byte)0);}
                    }
                default:
                    if(!number.matches("[1-9][0-9]{6}"))throw new IllegalArgumentException("Enter a seven-digit DMR ID");
                    int radio=Integer.parseInt(number);
                    if(current.network!=null){
                        if(!suffix.getText().matches("[0-9]{2}"))throw new IllegalArgumentException("Use a two-digit suffix");
                        radio=radio*100+Integer.parseInt(suffix.getText());
                    }
                    var client=new Master(c,radio,LoginInput.endpointHost(server),current==BRANDMEISTER?54006:LoginInput.endpointPort(server),d,password,s,echo);
                    return guarded(client);
            }
        }finally{Arrays.fill(password,(byte)0);Arrays.fill(proxy,(byte)0);}
    }
    private static Master guarded(Master client){
        client.setupPath=new MacPath.Dial();
        return client;
    }
    void lock(boolean busy){
        for(var child:fields.getComponents())child.setEnabled(!busy);
        connect.setText(busy?"Disconnect":"Connect");connect.setBackground(busy?new Color(0x37252c):Conduit.MINT);connect.setForeground(busy?new Color(0xffb7b0):Conduit.NAVY);
        listen.setEnabled(!busy);remember.setEnabled(!busy);loginHint();
    }
}
