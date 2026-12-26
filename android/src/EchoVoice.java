package local.relay.voice;

import java.util.Arrays;

/** EchoLink full-rate GSM, four 20 ms frames per datagram. */
final class EchoVoice {
    java.util.function.BooleanSupplier playbackGuard;
    long arrived=Long.MIN_VALUE;
    final int sequence;
    final byte[] payload;
    private final long sourceTime;
    private EchoVoice(int seq,long sourceTime,byte[] data){
        sequence=seq;this.sourceTime=sourceTime;payload=data;
    }
    boolean samePacket(EchoVoice other){
        return other!=null&&sequence==other.sequence&&sourceTime==other.sourceTime&&Arrays.equals(payload,other.payload);
    }

    static boolean valid(byte[] data,int offset){
        if(data==null||data.length-offset<132)return false;
        for(int i=0;i<132;i+=33)if((data[offset+i]&240)!=208)return false;
        return true;
    }
    static byte[] packet(int sequence,byte[] data){
        if(!valid(data,0)||data.length!=132)throw new IllegalArgumentException();
        byte[] wire=new byte[144];
        wire[0]=(byte)192;wire[1]=3;
        wire[2]=(byte)(sequence>>>8);wire[3]=(byte)sequence;
        System.arraycopy(data,0,wire,12,132);
        return wire;
    }
    static EchoVoice parse(byte[] wire,int length){
        if(length!=144||wire==null||wire.length<length||wire[0]!=(byte)192||
           wire[1]!=3||!valid(wire,12))return null;
        // Preserve timestamp and source bytes even when a station reuses a sequence.
        long sourceTime=0;
        for(int i=4;i<12;i++)sourceTime=(sourceTime<<8)|(wire[i]&255L);
        return new EchoVoice((wire[2]&255)*256+(wire[3]&255),sourceTime,Arrays.copyOfRange(wire,12,144));
    }
}
