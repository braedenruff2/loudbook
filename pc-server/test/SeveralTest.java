package com.loudbook.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The app's own voice code (Voice, PcPick, PcStore, PcLink) against two real PC servers that are stopped, frozen and
 * started again while a chapter is read. several.sh runs it. Args: folder, main port, its code, backup port, its code.
 */
public class SeveralTest {
    static int bad = 0, n = 0;
    static void ok(String what, boolean good) { n++; System.out.println((good ? "ok    " : "FAIL  ") + what); if (!good) bad++; }

    static String dir; static int[] port = new int[2];
    static volatile boolean home = true;
    /** Tells several.sh what to do with a server (stop, start, freeze, thaw), and waits until it's done. */
    static void pc(int which, String cmd) throws Exception {
        java.io.File f = new java.io.File(dir, "cmd"), t = new java.io.File(dir, "cmd.new");
        java.nio.file.Files.write(t.toPath(), ((which == 0 ? "main " : "backup ") + cmd + "\n").getBytes());
        if (!t.renameTo(f)) throw new Exception("command");
        long end = System.currentTimeMillis() + 20000;
        while (f.exists()) { if (System.currentTimeMillis() > end) throw new Exception("no one did: " + cmd); Thread.sleep(20); }
    }
    /** The home network's part in finding PCs: passes "LOUDBOOK?" on to both servers and brings the answers back. */
    static void network() throws Exception {
        DatagramSocket s = new DatagramSocket(new InetSocketAddress("127.0.0.1", PcLink.PORT + 1));
        Thread t = new Thread(() -> {
            byte[] b = new byte[600];
            while (true) try {
                DatagramPacket q = new DatagramPacket(b, b.length); s.receive(q);
                if (!home) continue;
                byte[] what = Arrays.copyOf(q.getData(), q.getLength()); InetSocketAddress who = (InetSocketAddress) q.getSocketAddress();
                for (int p : port) new Thread(() -> {
                    try (DatagramSocket x = new DatagramSocket()) {
                        x.setSoTimeout(250);
                        x.send(new DatagramPacket(what, what.length, InetAddress.getByName("127.0.0.1"), p + 1));
                        DatagramPacket r = new DatagramPacket(new byte[600], 600); x.receive(r);
                        s.send(new DatagramPacket(r.getData(), r.getLength(), who));
                    } catch (Exception ignored) { }
                }).start();
            } catch (Exception e) { return; }
        });
        t.setDaemon(true); t.start();
    }

    static Voice voice; static SharedPreferences prefs;
    static void phoneVoice(boolean there) throws Exception {
        java.lang.reflect.Field f = Voice.class.getDeclaredField("tts"); f.setAccessible(true);
        f.set(voice, there ? new com.k2fsa.sherpa.onnx.OfflineTts() : null);
    }
    static String who(Voice.Clip c) { return c.src.startsWith("your PC MAIN") ? "M" : c.src.startsWith("your PC LAB") ? "L" : c.src.startsWith("this phone") ? "p" : "?"; }

    interface At { void go() throws Exception; }
    /**
     * Reads sentences as ReaderService does: 8 made ahead on one thread, played in order in real time. at[i] happens when
     * sentence i starts playing. Returns who read each one; wait[0] gets the longest silence in ms after the first sentence.
     */
    static String read(int count, java.util.Map<Integer, At> at, long[] wait) throws Exception {
        ExecutorService synth = Executors.newSingleThreadExecutor();
        List<Future<Voice.Clip>> clips = new ArrayList<>();
        StringBuilder s = new StringBuilder();
        final double[] queued = {0};
        long free = 0; wait[0] = 0;
        for (int i = 0; i < count; i++) {
            while (clips.size() < Math.min(count, i + 8)) {
                final int k = clips.size();
                clips.add(synth.submit(() -> {
                    double q; synchronized (queued) { q = queued[0]; }
                    int w = (int) Math.min(Voice.PC_WAIT_MS, Math.max(7000, Math.round(q * 1000) + 4000));
                    Voice.Clip c = voice.speak("Sentence " + k + " of it.", 3, 1f, w);
                    synchronized (queued) { queued[0] += c.seconds(); }
                    return c;
                }));
            }
            Voice.Clip c = clips.get(i).get();
            long now = System.currentTimeMillis();
            if (i > 0 && now > free) wait[0] = Math.max(wait[0], now - free);
            At x = at.get(i);
            if (x != null) x.go();
            s.append(who(c));
            long end = Math.max(now, free) + Math.round(c.seconds() * 1000);
            long left = end - System.currentTimeMillis();
            if (left > 0) Thread.sleep(left);
            free = Math.max(end, System.currentTimeMillis() - 5);
            synchronized (queued) { queued[0] -= c.seconds(); }
        }
        synth.shutdownNow();
        return s.toString();
    }
    static java.util.Map<Integer, At> map(Object... kv) { java.util.Map<Integer, At> m = new java.util.HashMap<>(); for (int i = 0; i < kv.length; i += 2) m.put((Integer) kv[i], (At) kv[i + 1]); return m; }
    static void afresh() { voice.picker().reset(); }
    static final long GAP = 150;                                 // ms of silence between sentences nobody would notice (the test's own jitter)

    public static void main(String[] a) throws Exception {
        dir = a[0]; port[0] = Integer.parseInt(a[1]); port[1] = Integer.parseInt(a[3]);
        PcLink.BROADCAST = "127.0.0.1";
        network();
        Context ctx = new Context(new java.io.File(dir));
        prefs = ctx.getSharedPreferences("lb", 0);
        voice = new Voice(); voice.attach(ctx); phoneVoice(true);

        // the pairing from before this version (one PC, the old settings only) goes on working
        PcLink m = PcLink.pair("127.0.0.1", port[0], a[2], "Test phone");
        prefs.edit().putString("pcHost", m.host).putInt("pcPort", m.port).putString("pcFp", m.fp).putString("pcToken", m.token).putString("pcName", "MAIN").putBoolean("pcOn", true).apply();
        ok("the old pairing is the main PC", voice.pcs().size() == 1 && voice.pcs().get(0).label().equals("MAIN"));
        Voice.Clip c = voice.speak("Hello there.", 3, 1f);
        ok("one PC: it reads, worded as before (" + c.src + ")", c.src.startsWith("your PC: "));

        // the backup is paired as the app does it
        PcStore store = new PcStore(ctx);
        PcLink l = PcLink.pair("127.0.0.1", port[1], a[4], "Test phone");
        store.paired(new PcPick.Pc(l.fp, l.token, "LAB", l.host, l.port, l.host, "", true));
        ok("two PCs, main one first", voice.pcs().size() == 2 && voice.pcs().get(0).label().equals("MAIN") && voice.pcs().get(1).label().equals("LAB"));
        ok("each with its own key", !m.token.equals(l.token) && !m.fp.equals(l.fp));
        afresh();

        long[] w = new long[1];
        String s = read(6, map(), w);
        ok("both on: the main PC reads (" + s + ")", s.equals("MMMMMM"));

        s = read(30, map(3, (At) () -> pc(0, "stop")), w);
        ok("main paused mid-chapter: the backup goes on (" + s + ")", s.matches("M+L+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);

        s = read(50, map(3, (At) () -> pc(0, "start")), w);
        ok("main back mid-chapter: it takes over again (" + s + ")", s.matches("L+M+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);

        s = read(30, map(3, (At) () -> pc(0, "freeze")), w);
        ok("main falls asleep in the middle of a sentence: the backup goes on (" + s + ")", s.matches("M+L+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);
        pc(0, "thaw");
        Thread.sleep(1500); afresh();

        // switched off at the wall: connections to it get no answer at all, not even a refusal
        ServerSocket[] hole = {null}; List<Socket> held = new ArrayList<>();
        s = read(30, map(3, (At) () -> {
            pc(0, "stop");
            for (int t = 0; hole[0] == null; t++) try { ServerSocket z = new ServerSocket(); z.setReuseAddress(true); z.bind(new InetSocketAddress(port[0]), 1); hole[0] = z; } catch (Exception e) { if (t > 100) throw e; Thread.sleep(20); }
            for (int k = 0; k < 6; k++) { Socket q = new Socket(); held.add(q); try { q.connect(new InetSocketAddress("127.0.0.1", port[0]), 60); } catch (Exception ignored) { } }
        }), w);
        ok("main switched off at the wall: the backup goes on (" + s + ")", s.matches("M+L+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);
        for (Socket q : held) q.close();
        hole[0].close();

        s = read(40, map(3, (At) () -> pc(1, "stop")), w);
        ok("both off: the phone's own voice goes on (" + s + ")", s.matches("L+p+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);

        s = read(50, map(3, (At) () -> pc(1, "start")), w);
        ok("backup back: it takes over from the phone (" + s + ")", s.matches("p+L+"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);

        // the app opened with the main PC off and the phone's voice not loaded
        afresh(); phoneVoice(false);
        long t0 = System.currentTimeMillis();
        ok("opened with the main PC off: a PC is there", voice.checkPc() && voice.ready());
        c = voice.speak("The first sentence.", 3, 1f);
        ok("  the backup reads (" + c.src + "), " + (System.currentTimeMillis() - t0) + " ms after opening", who(c).equals("L") && System.currentTimeMillis() - t0 < 4500);
        pc(1, "stop");
        try { voice.speak("Nobody there.", 3, 1f); ok("no PC and no phone voice yet: the app is told to load it", false); }
        catch (Voice.NeedLocal e) { ok("no PC and no phone voice yet: the app is told to load it", true); }
        phoneVoice(true); pc(1, "start");

        // a recorded voice and the best quality belong to the main PC: the backup reads with Kokoro and the choice is kept
        afresh(); prefs.edit().putString("pcVoice", "0123456789ab").putString("pcEngine", "best").apply();
        c = voice.speak("In the recorded voice, if it can.", 3, 1f);
        ok("recorded voice chosen, backup reads (" + c.src + ")", who(c).equals("L"));
        ok("  the choice is kept for the main PC", prefs.getString("pcVoice", "").equals("0123456789ab"));
        prefs.edit().remove("pcVoice").putString("pcEngine", "natural").apply();

        // away from home: nothing answers on the home network; each PC has a Tailscale address (127.0.0.2 and .3 here)
        pc(0, "start");
        for (PcPick.Pc p : store.load()) { final String ts = p.label().equals("MAIN") ? "127.0.0.2" : "127.0.0.3"; store.update(p.fp, x -> new PcPick.Pc(x.fp, x.token, x.name, "127.0.0.9", x.port, "127.0.0.9", ts, true)); }
        home = false; afresh();
        s = read(5, map(), w);
        ok("away from home: the main PC through Tailscale (" + s + ", " + store.load().get(0).host + ")", s.equals("MMMMM") && store.load().get(0).host.equals("127.0.0.2"));
        s = read(40, map(3, (At) () -> pc(0, "stop")), w);
        ok("away, main paused: the backup through Tailscale (" + s + ")", s.matches("M+p{0,8}L+") && store.load().get(1).host.equals("127.0.0.3"));
        ok("  no silence (" + w[0] + " ms)", w[0] < GAP);
        pc(0, "start"); home = true;

        // files: only from the main PC, and said so when it's off
        store.save(PcPick.withPaired(store.load().subList(0, 0), new PcPick.Pc(m.fp, m.token, "MAIN", "127.0.0.1", port[0], "127.0.0.1", "", true)));
        store.paired(new PcPick.Pc(l.fp, l.token, "LAB", "127.0.0.1", port[1], "127.0.0.1", "", true));
        ok("audiobooks: from the main PC", PcReach.reach(ctx).port == port[0]);
        pc(0, "stop");
        try { PcReach.reach(ctx); ok("audiobooks with the main PC off", false); }
        catch (java.io.IOException e) { ok("audiobooks with the main PC off: \"" + e.getMessage() + "\"", e.getMessage().contains("only on MAIN") && e.getMessage().contains("LAB")); }

        // a backup made the main PC, and PCs forgotten
        store.makeMain(l.fp); ok("made main", store.load().get(0).label().equals("LAB") && store.load().size() == 2);
        store.remove(l.fp); ok("forgotten: the other one is the main PC now", store.load().size() == 1 && store.load().get(0).label().equals("MAIN"));
        store.remove(m.fp); ok("none left", store.load().isEmpty() && voice.pcLink() == null && !voice.pcOk());
        ok("the phone reads", who(voice.speak("On its own.", 3, 1f)).equals("p"));

        System.out.println(bad == 0 ? "SEVERAL PCS TEST OK (" + n + " checks)" : bad + " FAILED of " + n);
        System.exit(bad == 0 ? 0 : 1);
    }
}
