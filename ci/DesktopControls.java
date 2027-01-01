package local.relay.voice;

import java.awt.*;
import javax.swing.*;
import com.formdev.flatlaf.FlatDarkLaf;

public final class DesktopControls {
    static AbstractButton find(Container root, String name) {
        for (Component c : root.getComponents()) {
            if (!c.isVisible()) continue;
            if (c instanceof AbstractButton b && name.equals(b.getAccessibleContext().getAccessibleName())) return b;
            if (c instanceof Container child) {
                var found = find(child, name);
                if (found != null) return found;
            }
        }
        return null;
    }

    static void click(Container root, String name) {
        var button = find(root, name);
        assert button != null && button.isEnabled() : name;
        button.doClick(0);
    }

    static void check(Conduit app) {
        var desk = app.desk;
        for (int i : new int[]{1,2,0,3}) {
            desk.nav[i].doClick(0);
            assert desk.page == i : "Navigation " + i;
        }
        var settings = desk.settings;
        String[][] paths = {
            settings.pages.containsKey("Call sign & radio IDs")
                ?new String[]{"Station","Call sign & radio IDs","Call sign & radio IDs"}
                :new String[]{"Station","Call sign","Station"},
            {"Radio","Caller information","Caller information"},
            {"Radio","Radio meter","Caller information"},
            {"Radio","Sound","Sound"},
            {"Radio","Push to talk","Push to talk"},
            {"Logbook","Recording & transcripts","Recording & transcripts"},
            {"Logbook","DigiQSL","Logbooks"},
            {"Logbook","QRZ Logbook","Logbooks"},
            {"Logbook","World Radio League Logbook","Logbooks"},
            {"Support","Help","Help"},
            {"Tools","Audio tests","Audio tests"}
        };
        for (var path : paths) {
            System.out.println("Checking " + String.join(" > ",path));
            click(settings.groups,path[0]);
            click(settings.lists,path[1]);
            assert settings.current == settings.pages.get(path[2]) && settings.current.isVisible() : path[1];
            if (path[1].equals("Caller information")) {
                String lookup = "RadioID lookup";
                for (String name : new String[]{"D-STAR first names","System Fusion first names","M17 first names"})
                    assert find(app.radio,name)==null;
                for (String name : new String[]{lookup,"NXDN · local Pi-Star list"}) {
                    assert find(app.radio,name).isSelected() : name;
                }
                var call = new Journal.Entry("sample", "12:00", "1234567", "TG 91", 7, "");
                var directory = app.radio.directory;
                var key = app.radio.key(call);
                directory.cache(key).put(call.caller(), "N0ABC;Alex;" + (System.currentTimeMillis() + 60000));
                assert app.radio.display(call).equals("Alex · N0ABC");
                for (boolean value : new boolean[]{false,true}) {
                    click(app.radio,lookup);
                    for(String type:new String[]{"liveDirectory","starNames","ysfNames","m17Names"})
                        assert directory.enabled(new CallerDirectory.Key(type,"N0ABC"))==value;
                    assert directory.enabled(new CallerDirectory.Key("nxdnNames","12345"));
                    assert app.prefs.getBoolean("liveDirectory",!value) == value;
                    assert app.radio.display(call).equals(value ? "Alex · N0ABC" : call.caller());
                }
            }
            if (path[1].equals("Audio tests")) {
                click((Container)settings.current,"Offline audio test  ·  EQ and mic level");
                var test = app.audioTests;
                assert test.visibleTest() && test.choices.length >= 12;
                for (int i=0; i<test.choices.length; i++) {
                    test.choices[i].doClick(0);
                    assert test.selected.ordinal() == i : test.choices[i].getText();
                }
            }
            settings.back.doClick(0);
            assert settings.current == settings.index;
            assert app.session == null;
        }
        desk.nav[0].doClick(0);
        var signal = new RadioSignal();
        assert RadioSignal.loss(signal.snapshot()).equals("—");
        for (int i = 0; i < 9; i++) signal.accept(true,false,0);
        assert RadioSignal.loss(signal.snapshot()).equals("0%");
        signal.accept(true,true,0);
        assert RadioSignal.loss(signal.snapshot()).equals("10%");
        boolean[] verified = {false};
        Timer close = new Timer(250, event -> {
            for (var w : app.getOwnedWindows()) {
                if (w instanceof JDialog dialog && dialog.isShowing()) {
                    verified[0] = "Receive diagnostics".equals(dialog.getTitle()) && hasStats(dialog);
                    dialog.dispose();
                }
            }
        });
        close.start();
        desk.stats.doClick(0);
        close.stop();
        assert verified[0] : "Stats should open receive diagnostics with underrun counts";
    }

    static boolean hasStats(Container root) {
        for (Component c : root.getComponents()) {
            if (c instanceof JLabel label && String.valueOf(label.getText()).contains("Playback underruns")) return true;
            if (c instanceof Container child && hasStats(child)) return true;
        }
        return false;
    }

    public static void main(String[] args) throws Exception {
        if (!Boolean.getBoolean("conduit.layoutTest") || !DesktopControls.class.desiredAssertionStatus())
            throw new IllegalStateException("Requires isolated preferences and assertions");
        try {
            SwingUtilities.invokeAndWait(() -> {
                FlatDarkLaf.setup();
                Skin.theme();
                try {
                    var app = new Conduit();
                    app.setSize(980,680);
                    app.addNotify();
                    app.validate();
                    check(app);
                } catch (Exception e) { throw new RuntimeException(e); }
            });
            System.out.println("PASS desktop controls");
        } catch (Throwable e) {
            e.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }
}
