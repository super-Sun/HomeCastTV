package com.codelphi.airplay;

final class NativeAudioDecoder {
    private NativeAudioDecoder() { }
    static native long open(int compressionType);
    static native byte[] decode(long handle, byte[] input);
    static native void close(long handle);
}
