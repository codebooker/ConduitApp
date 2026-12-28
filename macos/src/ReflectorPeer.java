package local.relay.voice;

import java.io.IOException;

interface ReflectorPeer {
    // A selector timeout can race the arrival of a valid keepalive. At
    // link expiry, check only packets already queued on this connection.
    // Count empty and malformed packets so noise cannot postpone recovery.
    final class Expiry {
        private long lastSeen=Long.MIN_VALUE;
        private int remaining,slots;
        // A protocol with numbered bursts may account for each distinct
        // voice slot once per expiry. Repeats still consume the noise budget.
        void creditSlot(int slot){
            int bit=1<<slot;
            if((slots&bit)==0){slots|=bit;remaining++;}
        }
        // REF and XRF also need to run their normal unlink on expiry.
        int queued(ReflectorPeer peer,byte[] buffer,long seen)throws IOException{
            if(lastSeen!=seen){lastSeen=seen;remaining=8;slots=0;}
            if(remaining<=0)return -1;
            remaining--;
            return peer.readNow(buffer);
        }
        int next(ReflectorPeer peer,byte[] buffer,long seen,String error)throws IOException{
            int n=queued(peer,buffer,seen);
            if(n<0)throw new IOException(error);
            return n;
        }
    }
    // Address changes, sends and audio callbacks can consume the whole
    // interval. Return to the receiver for its queued-reply check when
    // already due. Never pass a zero timeout to a blocking selector.
    default int readUntil(byte[] buffer,long deadline,java.util.function.LongSupplier clock)throws IOException{
        long left=deadline-clock.getAsLong();
        return left>0?readFor(buffer,left):0;
    }
    default void checkSetupPath()throws IOException{}
    default void wake(){}
    /** Nonblocking, -1 if no datagram is queued. Empty datagrams count. */
    default int readNow(byte[] buffer)throws IOException{return -1;}
    /** Check the current address before a retry can replace it. */
    default int pendingReply(byte[] buffer)throws IOException{return -1;}
    void send(byte[] data)throws IOException;
    default void sendPoll(byte[] data)throws IOException{send(data);}
    /** Wait up to milliseconds. Zero means a deadline, wakeup or empty datagram. */
    int readFor(byte[] buffer,long milliseconds)throws IOException;
}
