package local.relay.voice;
import java.io.*;
import java.nio.charset.StandardCharsets;
final class NxdnDirectoryTest {
    static NxdnDirectory read(String text)throws IOException{
        return NxdnDirectory.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)));
    }
    public static void main(String[] args)throws Exception{
        String header="RADIO_ID,CALLSIGN,FIRST_NAME,LAST_NAME,CITY,STATE,COUNTRY\n";
        NxdnDirectory d=read("\ufeff"+header+"12345,n1abc,Jane,Smith,,,\n12346,K2XYZ,unknown,,,,\n"+
            "12347,K2XYZ,Alex,,,,\n12347,N1ABC,Jane,,,,\n0,N1ABC,Jane,,,,\n65535,N1ABC,Jane,,,,\n"+
            "1234567,K2XYZ,John,,,,\n12348,12345,Invalid,,,,\n12349,N1ABC,Jane");
        assert d.display("12345").equals("N1ABC")&&d.find(12345).first.equals("Jane");
        assert d.find(12346).first.isEmpty();
        for(int id:new int[]{0,-1,65535,1234567,12347,12348,12349,13333})assert d.find(id)==null;
        assert d.display("12347").equals("12347")&&d.display("N1ABC").equals("N1ABC");
        for(String invalid:new String[]{"",header,header+"bad\n","<html>error"}){
            try{read(invalid);throw new AssertionError();}catch(IOException expected){}
        }
        System.out.println("NXDN directory passed");
    }
}
