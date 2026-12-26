package local.relay.voice;

import java.util.UUID;

/** Main thread only. New session, retune or desired state invalidates the prior action. */
final class AudioAction {
    static final class Stop {
        private final AudioAction scope=new AudioAction();
        private int capture;
        String offer(Object session,int destination,int generation){
            if(capture!=generation){scope.clear();capture=generation;}
            return scope.offer(session,destination,false);
        }
        boolean consume(String id,Object session,int destination,int generation){
            if(generation!=capture||!scope.matches(id,session,destination,false,true))return false;
            clear();return true;
        }
        void clear(){scope.clear();}
    }
    private String token;
    private Object owner;
    private int target;
    private boolean muted;
    void clear(){token=null;owner=null;}
    String offer(Object session,int destination,boolean state){
        if(session==null){clear();return null;}
        if(owner!=session||target!=destination||muted!=state){
            token=UUID.randomUUID().toString();
            owner=session;target=destination;muted=state;
        }
        return token;
    }
    // Only Unmute can make the speaker audible. Check once per valid tap,
    // including the interval before Android sends a call-mode callback.
    boolean permits(String id,Object session,int destination,boolean current,boolean desired,
            java.util.function.BooleanSupplier unlocked,java.util.function.BooleanSupplier callBlocked){
        if(!matches(id,session,destination,current,desired))return false;
        if(desired)return true;
        try{
            if(!unlocked.getAsBoolean())return false;
        }catch(RuntimeException unavailable){return false;}
        // Sampling can synchronously pause or replace the listening session.
        return !callBlocked.getAsBoolean()&&matches(id,session,destination,current,desired);
    }
    boolean matches(String id,Object session,int destination,boolean current,boolean desired){
        return token!=null&&token.equals(id)&&owner==session&&target==destination&&muted==current&&current!=desired;
    }
}
