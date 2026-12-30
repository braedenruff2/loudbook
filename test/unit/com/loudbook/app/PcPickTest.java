package com.loudbook.app;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Which PC reads (PcPick), with a pretend network and clock: main PC off, paused, back again, both off, away from home. */
public class PcPickTest {
    static int bad = 0, n = 0;
    static void eq(String what, Object want, Object got) { n++; if (!String.valueOf(want).equals(String.valueOf(got))) { bad++; System.out.println("FAIL " + what + ": wanted " + want + ", got " + got); } }

    /** The world: which PCs run, where the phone is, and what was sent to whom. */
    static final class World implements PcPick.Net, PcPick.Keep {
        List<PcPick.Pc> pcs = new ArrayList<>();
        Set<String> on = new HashSet<>();                       // fingerprints of PCs whose voice server runs
        boolean home = true, tailscale = true, udp = true;
        boolean slowAway = false; java.util.Map<String, Integer> askedFor = new java.util.HashMap<>();   // (the first answer comes without the Tailscale address)
        @Override public void pause(int ms) { }
        long now = 1_000_000;
        List<Runnable> later = new ArrayList<>(); boolean inline = true;
        List<String> opened = new ArrayList<>(); int asked = 0;  // connections opened (these can wake a PC), questions to the network
        String moved = "";                                       // the main PC's new address, if it changed
        @Override public List<PcPick.Pc> load() { return new ArrayList<>(pcs); }
        @Override public void update(String fp, UnaryOperator<PcPick.Pc> f) { for (int i = 0; i < pcs.size(); i++) if (pcs.get(i).fp.equals(fp)) pcs.set(i, f.apply(pcs.get(i))); }
        String lan(String fp) { return fp.equals("A") ? moved.isEmpty() ? "192.168.4.20" : moved : "192.168.4.39"; }
        String ts(String fp) { return fp.equals("A") ? "100.70.0.1" : "100.70.0.2"; }
        @Override public List<PcLink.Found> find(Set<String> wanted, int waitMs) {
            asked++;
            List<PcLink.Found> l = new ArrayList<>();
            if (home && udp) for (String fp : Arrays.asList("B", "A")) if (on.contains(fp)) l.add(new PcLink.Found(lan(fp), 8770, fp, "PC-" + fp));
            return l;
        }
        boolean reaches(String host, String fp) { return on.contains(fp) && (home && host.equals(lan(fp)) || tailscale && host.equals(ts(fp))); }
        @Override public PcLink.Health health(PcLink l, int ms) throws IOException {
            opened.add(l.fp + "@" + l.host);
            if (!reaches(l.host, l.fp)) throw new IOException("timed out");
            PcLink.Health h = new PcLink.Health("kokoro", "", false, 0); int k = askedFor.merge(l.fp, 1, Integer::sum); h.away = !tailscale || slowAway && k == 1 ? "" : ts(l.fp); return h;
        }
        @Override public long now() { return now; }
        @Override public void background(Runnable r) { if (inline) r.run(); else later.add(r); }
        @Override public void log(String s) { }
        void runLater() { List<Runnable> l = new ArrayList<>(later); later.clear(); for (Runnable r : l) r.run(); }
    }
    static PcPick.Pc pc(String fp) { return new PcPick.Pc(fp, "t" + fp, "PC-" + fp, fp.equals("A") ? "192.168.4.20" : "192.168.4.39", 8770, fp.equals("A") ? "192.168.4.20" : "192.168.4.39", fp.equals("A") ? "100.70.0.1" : "100.70.0.2", false); }

    /** One sentence, as Voice.speak does it: the PCs in turn, else the phone. */
    static String say(World w, PcPick p, boolean mid) {
        if (!p.checked()) p.check(false);
        for (PcPick.Pc x : p.toTry(mid)) {
            if (w.reaches(x.host, x.fp)) { p.good(x); return x.fp; }
            p.bad(x, "no answer");
        }
        return "phone";
    }
    static String say(World w, PcPick p) { return say(w, p, false); }
    /** Sentences read for this long, one every 5 seconds: who read them, runs shortened ("A A A B" = "AB"). */
    static String read(World w, PcPick p, int secs) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < secs; i += 5) { String x = say(w, p); if (s.length() < x.length() || !s.toString().endsWith(x)) s.append(x); w.now += 5000; }
        return s.toString();
    }
    static World two(String on) { World w = new World(); w.pcs.add(pc("A")); w.pcs.add(pc("B")); for (char c : on.toCharArray()) w.on.add("" + c); return w; }

    public static void main(String[] a) {
        // the order: main, backup, phone
        World w = two("AB"); PcPick p = new PcPick(w, w);
        eq("both on", "A", say(w, p));
        w.on.remove("A");
        eq("main paused mid-chapter: the very same sentence goes to the backup", "B", say(w, p));
        eq("and stays there", "B", read(w, p, 300));
        w.on.remove("B");
        eq("both off", "phone", say(w, p));
        eq("phone goes on", "phone", read(w, p, 120));
        w.on.add("B");
        eq("backup back: found at the next look", "B", read(w, p, 120));
        w.on.add("A");
        eq("main back", "BA", read(w, p, 1200));

        // a sentence begun on the backup is finished there; the next one goes to the main PC
        w = two("B"); p = new PcPick(w, w);
        eq("main off at the start", "B", say(w, p));
        w.on.add("A"); w.now += 120_000;
        eq("(looks, and finds it)", true, w.on.contains("A") && !p.toTry(true).isEmpty());
        eq("rest of the sentence: same PC", "B", say(w, p, true));
        eq("next sentence: main PC", "A", say(w, p, false));
        // ...unless that PC goes away in the middle of it
        w.on.remove("A");
        eq("gone in the middle of a sentence", "B", say(w, p, true));

        // the switch tells the app once each time
        w = two("AB"); p = new PcPick(w, w); final int[] sw = {0}; p.onSwitch = () -> sw[0]++;
        say(w, p); say(w, p); eq("no switch at the start", 0, sw[0]);
        w.on.remove("A"); say(w, p); say(w, p); eq("one switch", 1, sw[0]);

        // a sleeping main PC isn't woken: once it has answered the network's question, no connection is opened to it
        w = two("AB"); p = new PcPick(w, w); say(w, p);
        eq("learnt that it answers", true, w.pcs.get(0).heard);
        w.on.remove("A"); say(w, p); w.opened.clear(); w.asked = 0;
        eq("an evening on the backup", "B", read(w, p, 3 * 3600));
        int toA = 0; for (String s : w.opened) if (s.startsWith("A@")) toA++;
        eq("connections opened to the sleeping PC", 0, toA);
        eq("looked for about once a minute", true, w.asked >= 150 && w.asked <= 190);
        // the app opened again while it sleeps: not woken either
        w.opened.clear(); p = new PcPick(w, w); eq("app opened again", "B", say(w, p));
        for (String s : w.opened) if (s.startsWith("A@")) toA++;
        eq("still not woken", 0, toA);
        // "Look for my PCs now" does open one
        p.check(true); toA = 0; for (String s : w.opened) if (s.startsWith("A@")) toA++;
        eq("asked by hand: tried", 1, toA);

        // a network that doesn't pass the question on: connections, further and further apart
        w = two("B"); w.udp = false; p = new PcPick(w, w); eq("no broadcast", "B", say(w, p)); w.opened.clear();
        read(w, p, 2 * 3600); toA = 0; for (String s : w.opened) if (s.startsWith("A@192")) toA++;
        eq("few connections in 2 hours (" + toA + ")", true, toA >= 8 && toA <= 18);
        w.on.add("A"); eq("found all the same", "BA", read(w, p, 1300));

        // a main PC that comes and goes isn't followed each time
        w = two("AB"); p = new PcPick(w, w); say(w, p); int switches = 0; String last = "A";
        for (int i = 0; i < 720; i++) {                           // an hour; on for 20 s of every 40
            if (i % 8 < 4) w.on.add("A"); else w.on.remove("A");
            String x = say(w, p); if (!x.equals(last)) switches++; last = x; w.now += 5000;
        }
        eq("switches in an hour of dropping out (" + switches + ")", true, switches <= 16);   // (each time it waits twice as long, up to 16 minutes)
        // steady again: back to normal
        w.on.add("A"); read(w, p, 1000); eq("steady again", "A", read(w, p, 400));
        w.on.remove("A"); say(w, p); w.on.add("A"); eq("and one hiccup costs a minute at most", "BA", read(w, p, 70));

        // away from home: through Tailscale, in the same order; back home on the Wi-Fi
        w = two("AB"); p = new PcPick(w, w); say(w, p);
        w.home = false;
        String s1 = say(w, p); eq("out of the door: at most one sentence by the phone", true, s1.equals("phone") || s1.equals("A"));
        eq("then the main PC through Tailscale", "A", say(w, p));
        eq("its address", "100.70.0.1", w.pcs.get(0).host); eq("home address kept", "192.168.4.20", w.pcs.get(0).home);
        w.on.remove("A"); String s2 = say(w, p); if (s2.equals("phone")) s2 = say(w, p);
        eq("away, main off: the backup through Tailscale", "B", s2);
        w.on.add("A"); eq("away, main back", "BA", read(w, p, 700));
        w.tailscale = false; say(w, p); eq("away, Tailscale off", "phone", read(w, p, 200));
        w.home = true; eq("home again", "phoneA", read(w, p, 60)); eq("on the Wi-Fi", "192.168.4.20", w.pcs.get(0).host);
        // the app started away from home, main off
        w = two("B"); w.home = false; p = new PcPick(w, w); eq("started away, main off", "B", say(w, p));

        // a PC gives its Tailscale address only from the second answer on: both PCs' are learnt all the same, without a restart
        // (30 Dec: a backup paired at home was never reached away from home)
        w = new World(); w.slowAway = true; w.on.add("A"); w.on.add("B");
        for (String x : new String[]{"A", "B"}) w.pcs.add(new PcPick.Pc(x, "t", "PC-" + x, w.lan(x), 8770, w.lan(x), "", true));
        p = new PcPick(w, w); p.check(true);
        eq("both addresses known", "100.70.0.1 100.70.0.2", w.pcs.get(0).away + " " + w.pcs.get(1).away);
        w.home = false; w.on.remove("A"); say(w, p); eq("away, main off: the new backup reads", "B", read(w, p, 60));
        // Tailscale set up on them later: learnt while reading, and at once with "Look for my PCs now"
        w = new World(); w.tailscale = false; w.on.add("A"); w.on.add("B");
        for (String x : new String[]{"A", "B"}) w.pcs.add(new PcPick.Pc(x, "t", "PC-" + x, w.lan(x), 8770, w.lan(x), "", true));
        p = new PcPick(w, w); p.check(true); eq("no Tailscale yet", "", w.pcs.get(1).away);
        w.opened.clear(); read(w, p, 1200); eq("asked now and then, not all the time (" + w.opened.size() + ")", true, w.opened.size() <= 10);
        w.tailscale = true; p.check(true); eq("known at once when asked by hand", "100.70.0.2", w.pcs.get(1).away);

        // the main PC has a new address at home
        w = two("AB"); p = new PcPick(w, w); say(w, p); w.moved = "192.168.4.77";
        eq("new address: the backup meanwhile", "BA", read(w, p, 120)); eq("found", "192.168.4.77", w.pcs.get(0).host);

        // nothing waits for the network while reading: looking happens in the background
        w = two("AB"); p = new PcPick(w, w); say(w, p); w.inline = false; w.on.remove("A"); say(w, p); w.now += 120_000; w.asked = 0;
        eq("asks the backup at once", "B", say(w, p)); eq("nothing looked for yet", 0, w.asked);
        for (int i = 0; i < 5; i++) say(w, p); eq("one look at a time", 1, w.later.size()); w.runLater(); eq("looked", 1, w.asked);

        // slow, not gone: once is forgiven, twice in a row it's left for the backup; alone it's kept
        w = two("AB"); p = new PcPick(w, w); say(w, p); PcPick.Pc A = w.pcs.get(0);
        eq("slow once", false, p.slow(A, true)); eq("still first", "A", say(w, p));
        eq("slow again after a good one", false, p.slow(A, true)); eq("twice in a row", true, p.slow(A, true)); eq("left", "B", say(w, p));
        w = new World(); w.pcs.add(pc("A")); w.on.add("A"); p = new PcPick(w, w); say(w, p);
        for (int i = 0; i < 5; i++) eq("the only PC is kept", false, p.slow(w.pcs.get(0), false));

        // falling asleep: slow once, and the check in the background finds it gone, so the next sentence doesn't wait for it too
        w = two("AB"); p = new PcPick(w, w); say(w, p); w.inline = false; w.on.remove("A"); p.slow(w.pcs.get(0), true);
        eq("while it's checked, the others first", "BA", p.toTry(false).get(0).fp + p.toTry(false).get(1).fp); w.runLater();
        eq("gone", 1, p.toTry(false).size());
        w = two("AB"); p = new PcPick(w, w); say(w, p); w.inline = false; p.slow(w.pcs.get(0), true); w.runLater(); eq("only busy: first again", "A", say(w, p));

        // one PC, as before
        w = new World(); w.pcs.add(pc("A")); w.on.add("A"); p = new PcPick(w, w);
        eq("one PC", "A", say(w, p)); w.on.clear(); eq("off", "phone", say(w, p)); w.on.add("A"); eq("back within a minute", "phoneA", read(w, p, 70));
        w = new World(); p = new PcPick(w, w); eq("no PC paired", "phone", say(w, p)); eq("nothing asked", 0, w.asked);

        // the list: pairing, order, saving
        List<PcPick.Pc> l = new ArrayList<>(); l = PcPick.withPaired(l, pc("A")); l = PcPick.withPaired(l, pc("B"));
        eq("main first", "A", l.get(0).fp); eq("then the backup", "B", l.get(1).fp);
        l = PcPick.withPaired(l, new PcPick.Pc("A", "new", "PC-A", "192.168.4.21", 8770, "192.168.4.21", "", true));
        eq("paired again: keeps its place", "A new 2", l.get(0).fp + " " + l.get(0).token + " " + l.size()); eq("and its Tailscale address", "100.70.0.1", l.get(0).away);
        l = PcPick.withPaired(l, new PcPick.Pc("C", "c", "pc-b", "192.168.4.39", 8770, "", "", true));
        eq("Windows set up afresh: same name, same place", "C 2", l.get(1).fp + " " + l.size());
        l = PcPick.withPaired(l, new PcPick.Pc("D", "d", "192.168.4.50", "192.168.4.50", 8770, "", "", false));
        l = PcPick.withPaired(l, new PcPick.Pc("E", "e", "192.168.4.50", "192.168.4.50", 8770, "", "", false));
        eq("an address isn't a name", 4, l.size());
        eq("made main", "C", PcPick.makeFirst(l, 1).get(0).fp); eq("others keep their order", "A", PcPick.makeFirst(l, 1).get(1).fp);
        PcPick.Pc odd = new PcPick.Pc("ff", "to.k;en", "Zo\u00eb's PC; no. 2", "h", 8771, "", "100.64.0.9", true);
        List<PcPick.Pc> back = PcPick.decode(PcPick.encode(Arrays.asList(pc("B"), odd)));
        eq("saved and read back", "B ff to.k;en Zo\u00eb's PC; no. 2 8771 100.64.0.9 true", back.get(0).fp + " " + back.get(1).fp + " " + back.get(1).token + " " + back.get(1).name + " " + back.get(1).port + " " + back.get(1).away + " " + back.get(1).heard);
        eq("damaged text", 1, PcPick.decode("rubbish;" + PcPick.encode(Arrays.asList(pc("B"))) + ";!.!.!.!.!.!.!.!").size()); eq("none", 0, PcPick.decode("").size());
        eq("Tailscale addresses", "true true false false", PcPick.tailscale("100.64.0.1") + " " + PcPick.tailscale("100.127.255.1") + " " + PcPick.tailscale("100.128.0.1") + " " + PcPick.tailscale("192.168.4.39"));

        System.out.println(bad == 0 ? "PcPickTest: all " + n + " passed" : bad + " FAILED of " + n);
        System.exit(bad == 0 ? 0 : 1);
    }
}
