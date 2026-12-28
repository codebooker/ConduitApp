package local.relay.voice;
final class Main {
    static { System.loadLibrary("relay"); }
    static native short[] render(short[] raw,int mode);
    static native short[] decode(byte[] data);
    static native long newDecoder();
    static native long starDecoder();
    static native void freeStar(long decoder);
    static native short[] starFrame(long decoder,byte[] data);
    static native void freeDecoder(long decoder);
    static native short[] chunk(long decoder,byte[] data);
}
final class Parrot {
    static { System.loadLibrary("relay"); }
    static native long create(boolean star);
    static native void free(long p);
    static native byte[] encode(long p,short[] samples);
}
