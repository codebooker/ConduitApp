package local.relay.voice;

final class Bands {
    static final String DEFAULT="70CM";
    static final String[] OPTIONS={"70CM","2M","","1.25M","6M","10M","23CM","33CM","13CM","4M","12M","15M","17M","20M","30M","40M","60M","80M","160M","9CM","6CM","3CM","1.25CM","6MM","4MM","2.5MM","2MM","1MM","630M","2190M"};
    static String compact(String value){
        if(value.isEmpty())return "No\u00a0RF\u00a0band";
        int split=value.length()-(value.endsWith("CM")||value.endsWith("MM")?2:1);
        if(split<1||!value.endsWith("M"))return value;
        return value.substring(0,split)+"\u00a0"+value.substring(split).toLowerCase(java.util.Locale.US);
    }
    static String label(String value){
        if(value.isEmpty())return "No RF band";
        if(value.equals("1M"))return "1 meter";
        if(value.equals("1MM"))return "1 millimeter";
        if(value.endsWith("CM"))return value.substring(0,value.length()-2)+" centimeters";
        if(value.endsWith("MM"))return value.substring(0,value.length()-2)+" millimeters";
        if(value.endsWith("M"))return value.substring(0,value.length()-1)+" meters";
        return value;
    }
}
