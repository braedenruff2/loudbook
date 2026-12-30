package com.loudbook.app;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Kokoro, running on the phone through sherpa-onnx. The dictionaries and espeak-ng's data ship
 * inside the app (assets/kokoro) and are copied out as real files once per version; the model
 * and voices are downloaded once (see fetchPack).
 */
final class Voice {
    static final String TAG = "Loudbook";
    static final String DIR = "kokoro";

    /** Kokoro v1.0 English voices, best first, with sherpa-onnx's speaker numbers (see VoiceNames). */
    static final String[][] VOICES = VoiceNames.VOICES;
    /** A voice's name ("Heart"), or "voice N". */
    static String name(int sid) { return VoiceNames.kokoro(sid); }

    private OfflineTts tts;
    int sampleRate = 24000;
    int threads = 1;

    static final class Clip {
        final float[] samples; final int rate; final float madeAt; final long ms;
        /** Where the sound came from, in words ("this phone: Kokoro, Michael"), for "Which voice?"; null: not known. */
        String src;
        Clip(float[] s, int r, float speed, long ms) { samples = s; rate = r; madeAt = speed; this.ms = ms; }
        Clip from(String where) { src = where; return this; }
        double seconds() { return samples.length / (double) rate; }
    }
    /** Whether a clip is all silence (what speak gives for a scene break). */
    static boolean silent(Clip c) { for (float x : c.samples) if (x != 0f) return false; return true; }

    /** The model and voices (354 MB) aren't in the app itself, so updates stay small: they're
     *  downloaded once, from this app's own GitHub release, the first time. */
    static final String[][] PACK = {{"model.onnx", "325560556"}, {"voices.bin", "28200960"}};

    static boolean packInApk(Context ctx) {
        try { for (String h : ctx.getAssets().list(DIR)) if (h.equals("model.onnx")) return true; } catch (Exception ignored) { }
        return false;
    }
    static File packDir(Context ctx) { return new File(ctx.getFilesDir(), "voice"); }
    static boolean packReady(Context ctx) {
        if (packInApk(ctx)) return true;
        for (String[] f : PACK) { File x = new File(packDir(ctx), f[0]); if (x.length() != Long.parseLong(f[1])) return false; }
        return true;
    }
    static long packBytes() { long n = 0; for (String[] f : PACK) n += Long.parseLong(f[1]); return n; }

    /** Downloads whatever is missing of the voice files, reporting overall progress. */
    static void fetchPack(Context ctx, Net.Progress p) throws Exception {
        if (packInApk(ctx)) return;
        final long all = packBytes();
        long before = 0;
        for (String[] f : PACK) {
            final long base = before;
            long size = Long.parseLong(f[1]);
            Net.download(BuildInfo.VOICE_URL + f[0], new File(packDir(ctx), f[0]), size,
                (d, t) -> { if (p != null) p.on(base + d, all); });
            before += size;
        }
    }

    /** Slow (several seconds): call off the main thread. The voice files must be ready. */
    synchronized void load(Context ctx) throws Exception {
        if (tts != null) return;
        threads = fastCores();
        long t0 = System.currentTimeMillis();
        if (packInApk(ctx)) {
            AssetManager am = ctx.getAssets();
            OfflineTtsConfig config = config(DIR + "/model.onnx", DIR + "/voices.bin", DIR + "/tokens.txt",
                join(am, DIR, "lexicon-us-en.txt", "lexicon-zh.txt"), copyAssetDir(ctx, DIR + "/espeak-ng-data"));
            tts = new OfflineTts(am, config);
        } else {
            // everything as real files: the small parts come out of the app, the big ones were downloaded
            String small = copyAssetDir(ctx, DIR);
            File pack = packDir(ctx);
            StringBuilder lex = new StringBuilder();
            for (String n : new String[]{"lexicon-us-en.txt", "lexicon-zh.txt"})
                if (new File(small, n).exists()) { if (lex.length() > 0) lex.append(','); lex.append(small).append('/').append(n); }
            OfflineTtsConfig config = config(new File(pack, "model.onnx").getPath(), new File(pack, "voices.bin").getPath(),
                small + "/tokens.txt", lex.toString(), small + "/espeak-ng-data");
            tts = new OfflineTts(config);
        }
        sampleRate = tts.getSampleRate();
        try { tts.generate("Ready.", 3, 1.0f); } catch (Throwable t) { Log.w(TAG, "warm-up", t); }   // the first run is slow
        Log.i(TAG, "Kokoro loaded in " + (System.currentTimeMillis() - t0) + " ms, " + threads + " threads, " + tts.getNumSpeakers() + " voices");
    }

    private OfflineTtsConfig config(String model, String voices, String tokens, String lexicon, String dataDir) {
        OfflineTtsKokoroModelConfig kokoro = OfflineTtsKokoroModelConfig.builder()
            .setModel(model).setVoices(voices).setTokens(tokens).setLexicon(lexicon).setDataDir(dataDir).build();
        OfflineTtsModelConfig m = OfflineTtsModelConfig.builder()
            .setKokoro(kokoro).setNumThreads(threads).setDebug(false).setProvider("cpu").build();
        return OfflineTtsConfig.builder().setModel(m).setMaxNumSentences(1).build();
    }

    boolean ready() { return tts != null || pcOk(); }
    boolean localReady() { return tts != null; }

    // ---------------------------------------------------------------- the PC voice
    // When a PC is paired (pc-server on the PC), the speech is made there and the phone just plays
    // it, which saves its battery. If no PC can be reached, the phone's own voice takes over, and
    // the PCs are looked for again in the background.
    private Context app;
    // Several PCs can be paired: the main one first, then backups (a home lab, say). PcPick decides which one reads.
    private PcPick picker;
    volatile String lastSource = "";
    /** While the later parts of a sentence are made (its quotes in a second voice): stay with the PC that began it. */
    final ThreadLocal<Boolean> midSentence = ThreadLocal.withInitial(() -> false);

    void attach(Context c) {
        app = c.getApplicationContext();
        picker = new PcPick(new PcStore(app), new PcPick.Net() {
            @Override public java.util.List<PcLink.Found> find(java.util.Set<String> wanted, int waitMs) { return PcLink.discover(waitMs, wanted); }
            @Override public PcLink.Health health(PcLink l, int timeoutMs) throws java.io.IOException { return l.health(timeoutMs); }
            @Override public long now() { return android.os.SystemClock.elapsedRealtime(); }
            @Override public void background(Runnable r) { new Thread(r, "lb-find-pc").start(); }
            @Override public void log(String line) { Log.i(TAG, "PC voice: " + line); }
        });
    }
    PcPick picker() { return picker; }
    static android.content.SharedPreferences prefs(Context c) { return c.getSharedPreferences("lb", Context.MODE_PRIVATE); }

    /** The paired PCs, main one first; none if "read with my PC" is off. */
    java.util.List<PcPick.Pc> pcs() {
        if (app == null || !prefs(app).getBoolean("pcOn", false)) return new java.util.ArrayList<>();
        return new PcStore(app).load();
    }
    /** The PC in use (the main one while none answers); null if none is paired or "read with my PC" is off. */
    PcLink pcLink() {
        java.util.List<PcPick.Pc> l = pcs();
        if (l.isEmpty()) return null;
        PcPick.Pc c = picker.current();
        return (c != null ? c : l.get(0)).link();
    }
    /** The main PC: recorded voices, audiobooks and the best-quality recordings are only there. */
    PcLink mainLink() { java.util.List<PcPick.Pc> l = pcs(); return l.isEmpty() ? null : l.get(0).link(); }
    /** Whether the main PC is the one reading (or the only one paired). */
    boolean mainReads() {
        java.util.List<PcPick.Pc> l = pcs();
        if (l.isEmpty()) return false;
        PcPick.Pc c = picker.current();
        return c == null || c.fp.equals(l.get(0).fp);
    }
    /** Whether a PC answers just now. */
    boolean pcOk() { return picker != null && !pcs().isEmpty() && picker.anyOk(); }

    /** Looks for the PCs now (a few seconds at most). force: even one that seems to be asleep (it may wake it). */
    boolean checkPc(boolean force) { return !pcs().isEmpty() && picker.check(force); }
    boolean checkPc() { return checkPc(false); }

    /** Thrown when the PC failed and the phone's own voice isn't loaded yet. */
    static final class NeedLocal extends RuntimeException { NeedLocal(String m) { super(m); } }

    /**
     * How many threads to give Kokoro: one per fast core. Phones mix fast and slow cores, and a
     * thread that lands on a slow core holds all the others up, so the slow ones are left out.
     */
    static int fastCores() {
        int n = Math.max(1, Runtime.getRuntime().availableProcessors());
        java.util.List<Long> f = new java.util.ArrayList<>();
        File[] cpus = new File("/sys/devices/system/cpu").listFiles();
        if (cpus != null) for (File c : cpus) {
            if (!c.getName().matches("cpu\\d+")) continue;
            try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(new File(c, "cpufreq/cpuinfo_max_freq")))) {
                f.add(Long.parseLong(r.readLine().trim()));
            } catch (Exception ignored) { }
        }
        long top = 0;
        for (long x : f) top = Math.max(top, x);
        if (top == 0) return Math.max(1, Math.min(4, n / 2));
        int fast = 0;
        for (long x : f) if (x >= top * 0.7) fast++;
        return Math.max(1, Math.min(4, Math.min(fast, n)));
    }

    /** One chunk of speech. sid: speaker number; speed: 1.0 = normal. */
    Clip speak(String text, int sid, float speed) { return speak(text, sid, speed, PC_WAIT_MS); }
    static final int PC_WAIT_MS = 30000;
    /**
     * pcWaitMs: how long to wait for the PC's answer. Shorter when nothing is playing and this sentence is the one wanted
     * (a chapter's first): a PC that's slow just then (recording an audiobook, a long sentence with its best voice) left
     * up to half a minute of silence before the chapter started. Past that, this one sentence is read by the phone's
     * voice and the PC stays in use for the rest (it isn't taken as gone).
     */
    Clip speak(String text, int sid, float speed, int pcWaitMs) {
        long t0 = System.currentTimeMillis();
        // nothing to say (a scene break, a row of symbols): a short silence, without asking anyone
        if (!text.codePoints().anyMatch(Character::isLetterOrDigit)) return new Clip(new float[2400], 24000, speed, 0);
        java.util.List<PcPick.Pc> all = pcs();
        // (the PC reads at most 2000 letters of a request and drops the rest without saying so: a longer run-on sentence is
        // read by the phone's voice, all of it)
        // (the respelled text for Kokoro too: it can come out longer than the sentence)
        String kText = !all.isEmpty() ? Chapter.forKokoro(text) : null;
        String why = "";
        if (!all.isEmpty() && text.length() <= 2000 && kText.length() <= 2000) {
            if (!picker.checked()) picker.check(false);
            java.util.List<PcPick.Pc> ask = picker.toTry(midSentence.get());
            for (int k = 0; k < ask.size(); k++) {
                PcPick.Pc p = ask.get(k);
                boolean main = p.fp.equals(all.get(0).fp), another = k + 1 < ask.size();
                int wait = waitFor(k, another, tts != null, pcWaitMs);
                PcLink l = p.link();
                if (another) l.connectMs = 2000;                  // (another PC is there to take over at once)
                try {
                    String rec = main ? prefs(app).getString("pcVoice", "") : "";          // a voice recorded on the (main) PC
                    String engine = engineFor(prefs(app).getString("pcEngine", "natural"), main, picker.health(p));
                    // (the PC reads with Kokoro too when asked for it or when its natural voice can't: the same respellings as the phone's)
                    PcLink.Audio a;
                    try { a = l.speak(text, kText, sid, speed, engine, rec.isEmpty() ? null : rec, wait); }
                    catch (java.io.IOException e) {
                        String m = String.valueOf(e.getMessage());
                        // (the recorded voice was deleted on the PC, or it has no natural voice now: that isn't the PC being down, which
                        // sent every sentence to the phone's voice and searched the network again each time. Its own voices read instead.)
                        if (rec.isEmpty() || !(m.startsWith("PC said 404") || m.startsWith("PC said 409"))) throw e;
                        Log.w(TAG, "PC voice: the recorded voice can't be used (" + m + "): the PC's own voice reads");
                        prefs(app).edit().remove("pcVoice").apply();
                        a = l.speak(text, kText, sid, speed, engine, null, wait);
                    }
                    picker.good(p);
                    lastSource = "pc:" + a.engine;
                    float[] f = new float[a.pcm.length];
                    for (int i = 0; i < f.length; i++) f[i] = a.pcm[i] / 32768f;
                    // the natural voice comes at normal speed; the phone speeds it up as it plays
                    return new Clip(trim(f, a.rate), a.rate, a.madeAt, System.currentTimeMillis() - t0)
                        .from(pcSource(a.engine, rec, sid, all.size() > 1 ? p.label() : ""));
                } catch (Exception e) {
                    if (slowNotGone(e, wait) && (another || tts != null)) {
                        boolean left = picker.slow(p, another);
                        Log.i(TAG, "PC voice: " + p.label() + " gave no answer in " + wait + " ms for this sentence" + (left ? ", again: left for now" : ""));
                        Log.i("LoudbookTest", "pc slow: " + (another ? "the next PC reads this sentence" : "the phone's voice reads the sentence wanted now"));
                        why = " (your PC was slow to answer)";
                        continue;
                    }
                    Log.w(TAG, "PC voice failed", e);
                    picker.bad(p, String.valueOf(e.getMessage()));
                }
            }
        }
        return speakHere(text, sid, speed, t0, why);
    }

    /** How long to wait for PC number k's answer: a little is kept back for the next one when there is one. */
    static int waitFor(int k, boolean another, boolean phoneReady, int pcWaitMs) {
        if (another) return Math.max(4500, pcWaitMs - 5000);
        if (k > 0) return phoneReady ? Math.max(5000, pcWaitMs) : PC_WAIT_MS;
        return phoneReady ? pcWaitMs : PC_WAIT_MS;               // (the phone's voice must be there to take over)
    }
    /** The voice to ask a PC for: the one chosen on the main PC; on a backup, only what it can do (usually Kokoro). */
    static String engineFor(String chosen, boolean main, PcLink.Health h) {
        if (main) return chosen;
        if (h == null || !h.naturalOk || h.natural.isEmpty()) return "kokoro";
        return "best".equals(chosen) ? "natural" : chosen;
    }

    /** A read timeout on a shortened wait (the PC answered the connection, it's just busy): not the PC being down. */
    static boolean slowNotGone(Exception e, int waitMs) {
        if (waitMs >= PC_WAIT_MS || !(e instanceof java.net.SocketTimeoutException)) return false;
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.US);
        return !m.contains("connect");
    }

    private Clip speakHere(String text, int sid, float speed, long t0, String why) {
        if (tts == null) throw new NeedLocal("the voice isn't loaded");
        lastSource = "phone";
        GeneratedAudio a;
        String said = Chapter.forKokoro(text);
        synchronized (this) { a = tts.generate(said, sid, speed); }
        return new Clip(trim(a.getSamples(), a.getSampleRate()), a.getSampleRate(), speed, System.currentTimeMillis() - t0).from("this phone: Kokoro, " + name(sid) + why);
    }

    /** "your PC: ..." for a sentence the PC made: its engine, and the recorded voice or Kokoro speaker asked for. */
    static String pcSource(String engine, String rec, int sid) { return pcSource(engine, rec, sid, ""); }
    /** pc: its name, when there are several. */
    static String pcSource(String engine, String rec, int sid, String pc) {
        String s = pcSource1(engine, rec, sid);
        return pc.isEmpty() ? s : "your PC " + pc + s.substring("your PC".length());
    }
    private static String pcSource1(String engine, String rec, int sid) {
        String e = engine == null ? "" : engine;
        boolean mine = rec != null && !rec.isEmpty();
        String who = mine ? "your recorded voice" : name(sid);
        switch (e) {
            case "best": return "your PC: best quality (Chatterbox, made ahead), " + who;
            case "best-live": return "your PC: best quality (Chatterbox, made when asked), " + who;
            case "recorded": return "your PC: your recorded voice";
            case "natural": return "your PC: natural voice, " + who;
            case "kokoro": return "your PC: Kokoro, " + name(sid);
            default: return "your PC: " + (e.isEmpty() ? "" : e + ", ") + who;
        }
    }

    /** Clips one after another, with a short breath between (all at the first one's rate and speed). */
    static Clip join(java.util.List<Clip> clips, double gapSecs) {
        Clip first = clips.get(0);
        int rate = first.rate, gap = (int) (gapSecs * rate);
        int n = 0;
        for (Clip c : clips) n += (c.rate == rate ? c.samples.length : (int) ((long) c.samples.length * rate / c.rate)) + gap;
        float[] out = new float[Math.max(0, n - gap)];
        int at = 0; long ms = 0;
        for (int k = 0; k < clips.size(); k++) {
            Clip c = clips.get(k);
            float[] x = c.samples;
            if (c.rate != rate) {                                  // (a different engine: match the rate)
                float[] y = new float[(int) ((long) x.length * rate / c.rate)];
                for (int j = 0; j < y.length; j++) { double p = (double) j * c.rate / rate; int q = (int) p; double f = p - q;
                    y[j] = (float) (x[Math.min(q, x.length - 1)] * (1 - f) + x[Math.min(q + 1, x.length - 1)] * f); }
                x = y;
            }
            System.arraycopy(x, 0, out, at, Math.min(x.length, out.length - at));
            at += x.length + (k < clips.size() - 1 ? gap : 0);
            ms += c.ms;
        }
        Clip j = new Clip(out, rate, first.madeAt, ms);
        java.util.LinkedHashSet<String> srcs = new java.util.LinkedHashSet<>();
        for (Clip c : clips) if (c.src != null) srcs.add(c.src);
        if (!srcs.isEmpty()) j.src = String.join(" + ", srcs);
        return j;
    }

    /** Kokoro pads each sentence with silence; keep just a natural sliver so sentences and
     *  paragraphs run on like speech. */
    static float[] trim(float[] s, int rate) {
        if (s == null || s.length == 0) return s;
        final float quiet = 0.004f;
        int first = 0, last = s.length - 1;
        while (first < s.length && Math.abs(s[first]) < quiet) first++;
        while (last > first && Math.abs(s[last]) < quiet) last--;
        if (first >= last) return s;
        int from = Math.max(0, first - rate * 60 / 1000);
        int to = Math.min(s.length, last + 1 + rate * 140 / 1000);
        if (from == 0 && to == s.length) return s;
        float[] out = new float[to - from];
        System.arraycopy(s, from, out, 0, out.length);
        return out;
    }

    // ---------------------------------------------------------------- assets
    private static String join(AssetManager am, String dir, String... names) throws Exception {
        String[] have = am.list(dir);
        StringBuilder sb = new StringBuilder();
        for (String n : names) for (String h : have) if (h.equals(n)) { if (sb.length() > 0) sb.append(','); sb.append(dir).append('/').append(n); }
        return sb.toString();
    }
    /** Copies an asset folder into the app's private files once; returns the real path. */
    private static final java.util.Map<String, Boolean> knownWords = new java.util.HashMap<>();
    /**
     * Whether Kokoro's English dictionary has this word (lower case): for a word Kindle splits over
     * a page break. Reads through the dictionary (a few MB) each time, which is rare; off the main thread.
     */
    static boolean hasWord(Context ctx, String w) {
        synchronized (knownWords) { Boolean b = knownWords.get(w); if (b != null) return b; }
        String key = w + " ";
        // (the copy in the app's files is rewritten by copyAssetDir when a new version first loads the voice, maybe at this
        // very moment, and may be from an older version: the app's own copy is always whole. The file only if that fails.)
        boolean found = false, whole = false;
        int lines = 0;
        String from = "app";
        for (int attempt = 0; attempt < 2 && !whole; attempt++) {
            File f = new File(new File(ctx.getFilesDir(), DIR), "lexicon-us-en.txt");
            if (attempt == 1) { if (!f.exists()) break; from = "file"; }
            found = false; lines = 0;
            try (InputStream in = attempt == 0 ? ctx.getAssets().open(DIR + "/lexicon-us-en.txt") : new java.io.FileInputStream(f);
                 java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8), 65536)) {
                String line;
                while ((line = r.readLine()) != null) { lines++; if (line.startsWith(key)) { found = true; break; } }
                whole = true;
            } catch (Exception e) { Log.w(TAG, "dictionary (" + (attempt == 0 ? "app" : "file") + ")", e); }
        }
        // (a word not found in a dictionary cut short, ~178,000 lines, isn't remembered as not a word)
        if (whole && (found || lines > 100000)) synchronized (knownWords) { if (knownWords.size() > 500) knownWords.clear(); knownWords.put(w, found); }
        Log.i("LoudbookTest", "dictionary \"" + w + "\": " + found + " (" + from + ", " + lines + " lines" + (whole ? "" : ", unreadable") + ")");
        return found;
    }

    static String copyAssetDir(Context ctx, String assetDir) throws Exception {
        File dest = new File(ctx.getFilesDir(), assetDir);
        File done = new File(dest, ".copied-" + BuildInfo.VERSION);
        if (done.exists()) return dest.getAbsolutePath();
        copy(ctx.getAssets(), assetDir, dest);
        done.createNewFile();
        return dest.getAbsolutePath();
    }
    private static void copy(AssetManager am, String path, File dest) throws Exception {
        String[] kids = am.list(path);
        if (kids == null || kids.length == 0) {           // a file
            dest.getParentFile().mkdirs();
            // (written beside it and then put in its place: anything reading the old copy meanwhile never sees half a file)
            File tmp = new File(dest.getParentFile(), dest.getName() + ".part");
            try (InputStream in = am.open(path); OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (!tmp.renameTo(dest)) throw new java.io.IOException("can't replace " + dest);
            return;
        }
        dest.mkdirs();
        for (String k : kids) copy(am, path + "/" + k, new File(dest, k));
    }
}
