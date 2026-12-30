package com.k2fsa.sherpa.onnx;
public class GeneratedAudio {
    private final float[] s; private final int r;
    public GeneratedAudio(float[] s, int r) { this.s = s; this.r = r; }
    public int getSampleRate() { return r; }
    public float[] getSamples() { return s; }
}
