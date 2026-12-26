package local.relay.voice;

/** Automatic delivery is armed only by a new manual save. Never retry an ambiguous INSERT. */
final class QrzDelivery {
    static final String UNKNOWN="Upload uncertain. Check your QRZ log before retrying.";
    static boolean unchanged(String expected,String current){
        return expected!=null&&!expected.isEmpty()&&expected.equals(current);
    }
    static final String CHANGED="Contact changed. Review the current entry before sending.";
    static final String UNSAVED="Could not save the QRZ result locally. Check your online log before retrying.";
    static boolean eligible(boolean manual,boolean previouslySaved,boolean sent,String session,String station,String mine,String peer,String band){
        return manual&&!previouslySaved&&!sent&&!session.isEmpty()&&station.equals(mine)
            &&Contact.valid(mine)&&Contact.valid(peer)&&!mine.equals(peer)&&Qrz.hasBand(band);
    }
    interface Attempt {
        boolean claim() throws Exception;
        String post() throws Exception;
    }
    static String deliver(boolean connected,Attempt attempt){
        if(!connected)return null;
        try{
            if(!attempt.claim())return null;
        }catch(Exception e){return "Could not prepare QRZ upload. Check your saved key and try manually.";}
        try{return attempt.post();}
        catch(Exception e){return UNKNOWN;}
    }
}
