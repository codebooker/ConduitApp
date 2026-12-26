package local.relay.voice;

import java.io.*;
import java.net.*;
import java.util.function.BooleanSupplier;

/** Never overlap logins or switch a live conversation behind the operator's back. */
final class EchoRoute {
    enum Mode {DIRECT,AUTO,PROXY}
    static final class MediaUnavailable extends IOException {
        final boolean interrupted;
        MediaUnavailable(Exception cause){
            super(cause instanceof BindException?"EchoLink direct UDP ports unavailable":"EchoLink direct UDP setup failed",cause);
            interrupted=cause instanceof IOException&&EchoDirectory.Direct.interrupted((IOException)cause);
        }
    }
    static final class UnconfirmedLogout extends IOException {
        UnconfirmedLogout(IOException cause){super("EchoLink logout unconfirmed",cause);}
    }
    interface Attempt extends AutoCloseable {
        EchoDirectory directory();
        EchoPeer.State dial(EchoDirectory.Station station,byte[] password)throws IOException;
        void close()throws IOException;
    }
    interface Factory {Attempt open(boolean proxy)throws IOException;}
    // Interrupts can arrive before cancellation is visible to the owner.
    // Stop new work at each boundary, but still sign out a confirmed login.
    private static boolean active(BooleanSupplier running){
        return running.getAsBoolean()&&!Thread.currentThread().isInterrupted();
    }
    static EchoPeer.State connect(Mode mode,Factory factory,String target,byte[] password,BooleanSupplier running)throws IOException{
        if(mode==null)throw new IllegalArgumentException();
        boolean proxy=mode==Mode.PROXY;
        while(active(running)){
            Attempt attempt;
            try{attempt=factory.open(proxy);}
            catch(IOException e){
                if(proxy||mode!=Mode.AUTO||EchoDirectory.Direct.interrupted(e))throw e;
                proxy=true;continue;
            }
            EchoPeer.State result=null;
            boolean registered=false,signedOut=false;
            try(Attempt owned=attempt){
                if(!active(running))return EchoPeer.State.CLOSED;
                EchoDirectory directory=owned.directory();
                try{directory.update(EchoDirectory.Status.ONLINE,password);}
                catch(EchoDirectory.Direct.Unreachable unreachable){
                    // Connection failed before a login. A read timeout is ambiguous.
                    if(proxy||mode!=Mode.AUTO)throw unreachable;
                    proxy=true;continue;
                }
                registered=true;
                Throwable failure=null;
                try{
                    if(!active(running))return EchoPeer.State.CLOSED;
                    EchoDirectory.Station remote;
                    try{remote=directory.find(target);}
                    catch(SocketException|SocketTimeoutException|EOFException network){
                        // Listing is read-only. Continue only after confirmed logout and close.
                        if(proxy||mode!=Mode.AUTO)throw network;
                        proxy=true;
                        continue;
                    }
                    if(!active(running))return EchoPeer.State.CLOSED;
                    try{result=owned.dial(remote,password);}
                    catch(MediaUnavailable setup){
                        // No station probe has left this device. Both cleanup steps must succeed.
                        // A constructor can fail while closing a partially opened pair.
                        // A later peer close instead attaches the failure to the wrapper.
                        // In both cases stop any queued handoff after directory logout.
                        if(setup.getSuppressed().length!=0||setup.getCause().getSuppressed().length!=0)
                            throw new EchoDirectory.MediaCloseFailed(setup);
                        if(proxy||mode!=Mode.AUTO||setup.interrupted||!active(running))throw setup;
                        proxy=true;
                        continue;
                    }
                }catch(IOException|RuntimeException e){
                    failure=e;throw e;
                }finally{
                    try{directory.update(EchoDirectory.Status.OFFLINE,password);signedOut=true;}
                    catch(IOException logout){
                        if(failure!=null)failure.addSuppressed(logout);
                        else if(running.getAsBoolean())throw logout;
                    }
                }
            }catch(IOException cleanup){
                // A terminal peer response outranks a later logout or socket
                // error. Do not redial, including via proxy after failed logout.
                if(result==EchoPeer.State.LEFT||result==EchoPeer.State.REFUSED||
                        result==EchoPeer.State.UNANSWERED)return result;
                if(result==EchoPeer.State.EXPIRED||result==EchoPeer.State.LOST||registered&&!signedOut)
                    throw new UnconfirmedLogout(cleanup);
                throw cleanup;
            }
            if(result!=EchoPeer.State.UNANSWERED||proxy||mode!=Mode.AUTO)return result;
            proxy=true;
        }
        return EchoPeer.State.CLOSED;
    }
}
