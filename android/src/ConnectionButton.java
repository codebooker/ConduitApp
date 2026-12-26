package local.relay.voice;

import java.util.function.BooleanSupplier;

/** Audio frames can arrive during a press. Only the connection and action matter here. */
final class ConnectionButton extends GuardedButton {
    ConnectionButton(Main owner){super(owner);}
    @Override BooleanSupplier snapshot(){
        Master session=owner.master,pending=owner.joining;
        int selected=owner.groups.selected;
        boolean linked=owner.online,switching=owner.switching,stopped=owner.audioStopped,blocked=owner.serviceBlocked;
        HandsetIssue issue=owner.handsetIssue;
        String label=getText().toString();
        return ()->session==owner.master&&pending==owner.joining&&selected==owner.groups.selected
            &&linked==owner.online&&switching==owner.switching&&stopped==owner.audioStopped&&blocked==owner.serviceBlocked
            &&issue==owner.handsetIssue&&label.contentEquals(getText());
    }
}
