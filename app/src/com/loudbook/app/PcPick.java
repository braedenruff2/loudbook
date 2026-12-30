package com.loudbook.app;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Which paired PC reads: several PCs in order (the main PC, then backups such as a home lab), then the phone's own voice.
 * Plain Java, no Android classes, so it can be tested on its own (PcPickTest, and pc-server/test/several.sh with real servers).
 *
 * - A sentence goes to the first PC known to be there. If that one fails, the next is asked for the same sentence.
 * - A PC that didn't answer isn't asked again for sentences: it's looked for in the background, so nothing waits for it.
 *   Off, asleep, paused (its voice server stopped) and unreachable all look the same here: no answer.
 * - When a better PC answers again, the next whole sentence goes to it. Sentences already made are played as they are, so
 *   nothing is repeated or skipped. One that keeps dropping out is given longer and longer before it's used again.
 * - Looking for a PC at home is a question to the whole network (UDP), which only a running voice server answers. Opening a
 *   connection to a sleeping PC can wake it, so that's never done for a PC known to answer the question.
 */
final class PcPick {
    /** One paired PC. host: where it answered last; home: its last address on the home network; away: its Tailscale address. */
    static final class Pc {
        final String fp, token, name, host, home, away; final int port; final boolean heard;
        Pc(String fp, String token, String name, String host, int port, String home, String away, boolean heard) {
            this.fp = s(fp); this.token = s(token); this.name = s(name); this.host = s(host); this.port = port;
            this.home = s(home); this.away = s(away); this.heard = heard;
        }
        private static String s(String x) { return x == null ? "" : x; }
        Pc at(String h, int p) { return new Pc(fp, token, name, h, p, isAway(h) ? home : h, away, heard); }
        Pc foundAt(String h, int p) { return new Pc(fp, token, name, h, p, h, away, true); }
        Pc withAway(String a) { return new Pc(fp, token, name, host, port, home, a, heard); }
        boolean isAway(String h) { return !h.isEmpty() && (h.equals(away) || tailscale(h)); }
        String label() { return name.isEmpty() ? host : name; }
        PcLink link() { return new PcLink(host, port, fp, token); }
        PcLink link(String h) { return new PcLink(h, port, fp, token); }
    }

    /** Where the list of PCs is kept (on the phone: PcStore). */
    interface Keep { List<Pc> load(); void update(String fp, UnaryOperator<Pc> f); }
    /** The network and the clock (tests use their own). */
    interface Net {
        /** Asks the home network which PCs run a voice server; may stop early once every one in wanted has answered. */
        List<PcLink.Found> find(Set<String> wanted, int waitMs);
        PcLink.Health health(PcLink l, int timeoutMs) throws IOException;
        long now();
        void background(Runnable r);
        /** Waits (on a background thread). */
        default void pause(int ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
        void log(String line);
    }

    /** A PC looks its Tailscale address up only when asked, and answers without it that first time: asked again after this,
     *  and then now and then while it has none (Tailscale may be set up on it later). */
    static final int ASK_AGAIN_MS = 4000;
    static final long GAP_ASK = 300_000;
    static final int FIND_MS = 1200, HEALTH_MS = 3000, AWAY_MS = 5000;
    /** Between looks for a PC that isn't there: while no PC answers at all; on the home network; through Tailscale while
     *  another PC reads. By opening a connection at home: a minute at first, then longer each time up to the last one. */
    static final long GAP_NONE = 30_000, GAP_HOME = 60_000, GAP_AWAY = 300_000, GAP_TCP = 600_000;
    /** A PC that drops out sooner than this after it was taken (back) into use counts as dropping out again. */
    static final long STEADY = 300_000;
    static final long HOLD = 30_000, HOLD_MAX = 960_000;
    /** Slow answers in a row before a PC is left for the next one. */
    static final int SLOW_MAX = 2;

    private static final class St {
        boolean ok, resting; long since, nextTry, nextAsk; int drops, slow, misses; PcLink.Health health; String error = "";
    }

    private final Keep keep; private final Net net;
    private final Map<String, St> sts = new HashMap<>();
    private String using = "";
    private boolean looking, checked;
    /** Run (on whichever thread asked) when another PC takes over. */
    volatile Runnable onSwitch;

    PcPick(Keep keep, Net net) { this.keep = keep; this.net = net; }

    // ---------------------------------------------------------------- choosing
    /**
     * The PCs to ask for a sentence, best first; empty: the phone reads. mid: this is a later part of a sentence already
     * begun, so it stays with the same PC while that one answers. Never waits for the network.
     */
    synchronized List<Pc> toTry(boolean mid) {
        List<Pc> pcs = keep.load(), out = new ArrayList<>();
        lookAgain(pcs);
        for (Pc p : pcs) if (st(p).ok) out.add(p);
        if (out.isEmpty()) return out;
        // (one that was just too slow comes last while it's asked whether it's still there)
        for (int i = 0, m = out.size(); i < m; i++) if (st(out.get(i)).resting) { out.add(out.remove(i)); i--; m--; }
        if (mid) for (int i = 1; i < out.size(); i++) if (out.get(i).fp.equals(using)) { out.add(0, out.remove(i)); break; }
        take(out.get(0));
        return out;
    }
    private void take(Pc p) {
        if (p.fp.equals(using)) return;
        boolean first = using.isEmpty();
        using = p.fp;
        net.log("reading on " + p.label() + (first ? "" : " now"));
        Runnable r = onSwitch;
        if (r != null && !first) r.run();
    }

    /** The PC answered a sentence. */
    synchronized void good(Pc p) { St s = st(p); s.slow = 0; if (!s.ok) up(s, null); take(p); }

    /** The PC couldn't be reached (off, paused, asleep, out of range). */
    synchronized void bad(Pc p, String why) {
        St s = st(p);
        if (!s.ok) return;                                       // (another sentence found out first)
        long now = net.now();
        s.drops = now - s.since >= STEADY ? 0 : s.drops + 1;
        s.ok = false; s.resting = false; s.slow = 0; s.error = why == null ? "" : why;
        s.nextTry = now + Math.min(HOLD_MAX, HOLD << Math.min(10, Math.max(0, s.drops - 1)));
        net.log(p.label() + " didn't answer (" + s.error + ")");
        List<Pc> pcs = keep.load();
        for (Pc x : pcs) if (st(x).ok) return;
        // nobody left: look at once (the phone may just have left the house, where Tailscale takes over)
        look(pcs, false);
    }

    /** The PC took the connection but didn't make the sentence in time: busy, or falling asleep. It's asked in the background
     *  whether it's there, and the others read meanwhile. True: that's happened too often, it counts as gone. */
    synchronized boolean slow(Pc p, boolean othersThere) {
        St s = st(p);
        if (!othersThere || !s.ok) return false;
        if (++s.slow >= SLOW_MAX) { bad(p, "too slow"); return true; }
        if (!s.resting) {
            s.resting = true;
            net.background(() -> {
                try { PcLink.Health h = net.health(p.link(), HEALTH_MS); synchronized (PcPick.this) { s.resting = false; if (s.ok) s.health = h; } }
                catch (Exception e) { synchronized (PcPick.this) { s.resting = false; bad(p, msg(e)); } }
            });
        }
        return false;
    }

    // ---------------------------------------------------------------- looking for PCs
    /** Looks now and waits for the answer (several seconds at most). force: also by opening a connection at home. */
    boolean check(boolean force) {
        final List<Pc> pcs;
        Pc known = null;
        synchronized (this) {
            pcs = keep.load();
            checked = true;
            for (Pc p : pcs) if (st(p).ok) { known = p; break; }
        }
        if (pcs.isEmpty()) return false;
        if (known != null) {
            try { up(known, net.health(known.link(), HEALTH_MS)); if (!force) return true; }
            catch (Exception e) { bad(known, msg(e)); }
            if (force) synchronized (this) { for (Pc p : keep.load()) if (st(p).ok) { st(p).nextAsk = 0; askAway(p); } }
        }
        List<Pc> want = new ArrayList<>();
        synchronized (this) { for (Pc p : pcs) if (!st(p).ok) want.add(p); }
        if (!want.isEmpty()) reach(pcs, want, force, true);
        return anyOk();
    }
    synchronized boolean checked() { return checked; }

    /** While something is read: whether it's time to look for a PC that wasn't there. */
    private void lookAgain(List<Pc> pcs) {
        for (Pc p : pcs) if (st(p).ok) askAway(p);
        if (looking) return;
        List<Pc> want = new ArrayList<>();
        for (Pc p : pcs) { St s = st(p); if (!s.ok && net.now() >= s.nextTry) want.add(p); }
        if (!want.isEmpty()) look(want, false);
    }
    private void look(List<Pc> want, boolean force) {
        if (looking) return;
        looking = true;
        final List<Pc> w = new ArrayList<>(want);
        net.background(() -> {
            try { reach(keep.load(), w, force, false); }
            catch (RuntimeException e) { net.log("looking for a PC failed: " + e); }
            finally { synchronized (PcPick.this) { looking = false; } }
        });
    }

    /**
     * Looks for these PCs: first by asking the home network, then through Tailscale when none of the PCs is on this network.
     * wait: come back as soon as the best PC there is known (someone wants to read); otherwise when all is done.
     */
    private void reach(List<Pc> all, List<Pc> want, boolean force, boolean wait) {
        Set<String> wanted = new HashSet<>();
        if (wait) wanted.add(want.get(0).fp); else for (Pc p : want) wanted.add(p.fp);
        Map<String, PcLink.Found> found = new HashMap<>();
        for (PcLink.Found f : net.find(wanted, FIND_MS)) if (f.fp != null) found.put(f.fp, f);
        boolean home = false;
        for (Pc p : all) home |= found.containsKey(p.fp);
        final boolean atHome = home;
        // (the question to the network stopped at the best PC's answer: nothing is known about the others, they're looked for next)
        final boolean early = wait && found.keySet().containsAll(wanted);
        final int[] left = {want.size()};
        final boolean[] done = new boolean[want.size()];
        for (int i = 0; i < want.size(); i++) {
            final Pc p = want.get(i); final int k = i; final PcLink.Found f = found.get(p.fp);
            Runnable r = () -> {
                try { if (f != null || !early) ask(p, f, atHome, force); }
                finally { synchronized (left) { left[0]--; done[k] = true; left.notifyAll(); } }
            };
            if (wait) net.background(r); else r.run();
        }
        if (!wait) return;
        // the best one that answers; a backup's answer waits a moment for a better PC's
        long okSince = 0;
        synchronized (left) {
            while (left[0] > 0) {
                boolean better = false, ok = false;                  // (better: a PC before the first answering one is still being asked)
                for (int i = 0; i < want.size() && !ok; i++) { if (done[i]) { synchronized (this) { ok = st(want.get(i)).ok; } } else better = true; }
                if (ok && !better) return;
                if (ok) { if (okSince == 0) okSince = System.currentTimeMillis(); else if (System.currentTimeMillis() - okSince > 1500) return; }
                try { left.wait(200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void ask(Pc p, PcLink.Found f, boolean atHome, boolean force) {
        String why = atHome ? "it's off, asleep or paused" : "no answer";
        boolean opened = false;
        List<String> hosts = new ArrayList<>();
        if (f == null) {
            String lan = !p.home.isEmpty() ? p.home : p.isAway(p.host) ? "" : p.host;
            String ts = !p.away.isEmpty() ? p.away : p.isAway(p.host) ? p.host : "";
            // (a PC that has answered the network's question before, and doesn't now, isn't running here: left asleep)
            if ((force || !p.heard) && !lan.isEmpty()) hosts.add(lan);
            if (!atHome && !ts.isEmpty()) hosts.add(p.isAway(p.host) ? 0 : hosts.size(), ts);
        } else hosts.add(f.host);
        for (String h : hosts) {
            boolean ts = f == null && p.isAway(h);
            try {
                PcLink.Health got = net.health(f != null ? new PcLink(f.host, f.port, p.fp, p.token) : p.link(h), ts ? AWAY_MS : HEALTH_MS);
                keep.update(p.fp, x -> f != null ? x.foundAt(f.host, f.port) : x.at(h, x.port));
                net.log(p.label() + " answers at " + h);
                up(p, got);
                return;
            } catch (Exception e) { why = msg(e); opened |= f == null && !ts; }
        }
        synchronized (this) {
            St s = st(p);
            if (s.ok) return;
            s.error = why;
            long gap = opened ? Math.min(GAP_TCP, GAP_HOME << Math.min(10, s.misses++)) : !anyOk() ? GAP_NONE : atHome ? GAP_HOME : GAP_AWAY;
            s.nextTry = Math.max(s.nextTry, net.now() + gap);
        }
    }

    private void up(Pc p, PcLink.Health h) {
        synchronized (this) { St s = st(p); if (s.ok) s.health = h; else up(s, h); }
        if (h != null && !h.away.isEmpty()) keep.update(p.fp, x -> x.away.equals(h.away) ? x : x.withAway(h.away));
        else if (h != null) askAway(p);
    }
    /** Asks a PC that answers, but whose Tailscale address isn't known, for it once more, in the background. (It was asked only
     *  when it was found, so a backup paired at home was never reached away from home until the app was opened again.) */
    private synchronized void askAway(Pc p) {
        St s = st(p);
        if (!p.away.isEmpty() || net.now() < s.nextAsk) return;
        s.nextAsk = net.now() + GAP_ASK;
        net.background(() -> {
            net.pause(ASK_AGAIN_MS);
            try {
                String a = net.health(p.link(), HEALTH_MS).away;
                if (!a.isEmpty()) { keep.update(p.fp, x -> x.withAway(a)); net.log(p.label() + " is at " + a + " away from home"); }
            } catch (Exception ignored) { }                      // (whether it's there is for the sentences to find out)
        });
    }
    private void up(St s, PcLink.Health h) { s.ok = true; s.since = net.now(); s.error = ""; s.slow = 0; s.misses = 0; if (h != null) s.health = h; }

    // ---------------------------------------------------------------- what's known
    private St st(Pc p) { St s = sts.get(p.fp); if (s == null) sts.put(p.fp, s = new St()); return s; }
    synchronized boolean ok(Pc p) { return st(p).ok; }
    synchronized boolean anyOk() { for (Pc p : keep.load()) if (st(p).ok) return true; return false; }
    synchronized PcLink.Health health(Pc p) { return st(p).health; }
    synchronized String error(Pc p) { return st(p).error; }
    /** The PC sentences go to: the one in use while it answers, else the first that does, else null. */
    synchronized Pc current() {
        Pc first = null;
        for (Pc p : keep.load()) if (st(p).ok) { if (p.fp.equals(using)) return p; if (first == null) first = p; }
        return first;
    }
    /** Forget what was found out (settings changed); the next check starts afresh. */
    synchronized void reset() { sts.clear(); using = ""; checked = false; }

    private static String msg(Exception e) { String m = e.getMessage(); return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m; }
    /** One of Tailscale's own addresses (100.64.0.0 to 100.127.255.255). */
    static boolean tailscale(String h) { return h.matches("100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.\\d{1,3}\\.\\d{1,3}"); }

    // ---------------------------------------------------------------- the list
    /** Puts a newly paired PC in: the same PC again keeps its place, and so does one set up afresh (same name, new
     *  certificate); any other goes last, as a backup. */
    static List<Pc> withPaired(List<Pc> pcs, Pc n) {
        List<Pc> out = new ArrayList<>(pcs);
        int at = -1;
        for (int i = 0; i < out.size() && at < 0; i++) if (out.get(i).fp.equals(n.fp)) at = i;
        boolean named = !n.name.isEmpty() && !n.name.equals(n.host) && !n.name.matches("[0-9.:]+");
        for (int i = 0; i < out.size() && at < 0 && named; i++) if (out.get(i).name.equalsIgnoreCase(n.name)) at = i;
        if (at < 0) { out.add(n); return out; }
        Pc old = out.get(at);
        out.set(at, new Pc(n.fp, n.token, n.name.isEmpty() ? old.name : n.name, n.host, n.port, n.home, n.away.isEmpty() ? old.away : n.away, n.heard));
        return out;
    }
    static List<Pc> makeFirst(List<Pc> pcs, int i) { List<Pc> out = new ArrayList<>(pcs); if (i > 0 && i < out.size()) out.add(0, out.remove(i)); return out; }

    /** The backups as one line of text for the phone's settings, and back. */
    static String encode(List<Pc> pcs) {
        StringBuilder sb = new StringBuilder();
        for (Pc p : pcs) {
            if (sb.length() > 0) sb.append(';');
            String[] f = {p.fp, p.token, p.name, p.host, String.valueOf(p.port), p.home, p.away, p.heard ? "1" : "0"};
            for (int i = 0; i < f.length; i++) sb.append(i > 0 ? "." : "").append(Base64.getUrlEncoder().withoutPadding().encodeToString(f[i].getBytes(StandardCharsets.UTF_8)));
        }
        return sb.toString();
    }
    static List<Pc> decode(String text) {
        List<Pc> out = new ArrayList<>();
        for (String one : (text == null ? "" : text).split(";")) {
            String[] f = one.split("\\.", -1);
            if (f.length < 8) continue;
            try {
                for (int i = 0; i < f.length; i++) f[i] = new String(Base64.getUrlDecoder().decode(f[i]), StandardCharsets.UTF_8);
                if (!f[0].isEmpty() && !f[1].isEmpty()) out.add(new Pc(f[0], f[1], f[2], f[3], Integer.parseInt(f[4]), f[5], f[6], "1".equals(f[7])));
            } catch (IllegalArgumentException ignored) { }          // (one damaged entry doesn't lose the others)
        }
        return out;
    }
}
