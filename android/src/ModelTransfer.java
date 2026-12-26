package local.relay.voice;

import java.io.*;
import java.security.MessageDigest;
import java.util.Locale;

/** A canceled or corrupt download must never replace the installed model. */
final class ModelTransfer {
    static class Failure extends IOException { Failure(String s){super(s);} }
    static final String CANCELED="Download canceled.";
    final long size;
    final String digest;
    volatile long bytes;
    volatile boolean canceled;
    private boolean committed;
    ModelTransfer(long size,String digest){this.size=size;this.digest=digest;}
    // Worker thread only. Check the bytes on disk even when length and mtime match.
    boolean verified(File model){
        if(!model.isFile()||model.length()!=size)return false;
        try(InputStream input=new FileInputStream(model)){
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            byte[] buf=new byte[65536];
            long remaining=size;
            while(remaining>0){
                int n=input.read(buf,0,(int)Math.min(remaining,buf.length));
                if(n<=0)return false;
                sha.update(buf,0,n);
                remaining-=n;
            }
            return input.read()==-1&&matches(sha);
        }catch(IOException|java.security.NoSuchAlgorithmException e){return false;}
    }
    private boolean matches(MessageDigest sha){
        return digest.equals(String.format(Locale.US,"%064x",new java.math.BigInteger(1,sha.digest())));
    }
    synchronized boolean cancel(){
        if(committed||canceled)return false;
        canceled=true;return true;
    }
    void check()throws Failure{if(canceled)throw new Failure(CANCELED);}
    int percent(){return (int)Math.min(99,bytes*100/size);}
    void receive(File model,InputStream input)throws Exception{
        File part=new File(model.getPath()+".part");
        try{
            check();
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            try(FileOutputStream out=new FileOutputStream(part)){
                byte[] data=new byte[65536];
                while(true){
                    check();
                    int n=input.read(data);
                    if(n<0)break;
                    if(n>size-bytes)throw new Failure("Unexpected model size. Nothing installed.");
                    out.write(data,0,n);sha.update(data,0,n);bytes+=n;
                }
                if(bytes!=size)throw new Failure("Download incomplete. Check your connection.");
                if(!matches(sha))
                    throw new Failure("The file failed verification. Nothing installed.");
                out.getFD().sync();
            }
            synchronized(this){
                check();
                if(!part.renameTo(model))throw new Failure("Could not install the file. Check device storage.");
                committed=true;
            }
        }finally{if(!committed)part.delete();}
    }
}
