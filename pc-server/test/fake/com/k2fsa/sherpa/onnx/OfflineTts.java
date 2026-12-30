package com.k2fsa.sherpa.onnx;
/** For several.sh: the phone's own voice without its model (a tone as long as the text). */
public class OfflineTts {
    public OfflineTts() { }
    public OfflineTts(OfflineTtsConfig c) { }
    public OfflineTts(android.content.res.AssetManager a, OfflineTtsConfig c) { }
    public int getSampleRate() { return 24000; }
    public int getNumSpeakers() { return 1; }
    public GeneratedAudio generate(String text, int sid, float speed) {
        float[] f = new float[(int) (24000 * 0.05 * text.length() / speed)];
        for (int i = 0; i < f.length; i++) f[i] = (float) (0.1 * Math.sin(i / 20.0));
        return new GeneratedAudio(f, 24000);
    }
}
