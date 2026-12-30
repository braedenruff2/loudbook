package com.loudbook.app;

import android.content.Context;
import android.util.Log;

import java.io.IOException;

/**
 * Finds the main PC wherever the phone is, for copying files from it (audiobook chapters, Kindle books): its last
 * address first, then a new address on the home Wi-Fi (found by its fingerprint), then its Tailscale address away from
 * home. The address that answered is kept, so the next request goes straight there. Only the main PC: a backup reads
 * aloud, but has no audiobooks.
 */
final class PcReach {
    static final String TAG = "Loudbook";

    private PcReach() { }

    /** A link to the main PC, which just answered. Runs on a background thread (up to about 15 seconds when nothing answers). */
    static PcLink reach(Context ctx) throws IOException {
        PcStore store = new PcStore(ctx);
        java.util.List<PcPick.Pc> pcs = store.load();
        if (pcs.isEmpty()) throw new IOException("pair with your PC first (\u2699 Settings \u203a PC voice \u203a Pair with my PC)");
        final PcPick.Pc p = pcs.get(0);
        // 1. where it was last
        PcLink l = p.link();
        if (answers(store, p, l, 4000)) return l;
        // 2. on the home Wi-Fi at a new address
        for (PcLink.Found f : PcLink.discover(1200, java.util.Collections.singleton(p.fp))) {
            if (f.fp == null || !f.fp.equals(p.fp) || f.host.equals(p.host) && f.port == p.port) continue;
            l = new PcLink(f.host, f.port, p.fp, p.token);
            if (answers(store, p, l, 4000)) {
                store.update(p.fp, x -> x.foundAt(f.host, f.port));
                Log.i(TAG, "PC moved to " + f.host);
                return l;
            }
        }
        // 3. away from home: through Tailscale (on, on this phone and the PC)
        if (!p.away.isEmpty() && !p.away.equals(p.host)) {
            l = p.link(p.away);
            if (answers(store, p, l, 8000)) {
                store.update(p.fp, x -> x.at(p.away, x.port));
                Log.i(TAG, "PC reached through Tailscale at " + p.away);
                return l;
            }
        }
        if (pcs.size() > 1) throw new IOException(onlyOnMain(p.label(), pcs.get(1).label()));
        throw new IOException(p.away.isEmpty()
            ? "your PC didn't answer. Away from home it's reached through Tailscale, but this phone doesn't know the PC's Tailscale address yet: run \u201cUse PC voice away from home.bat\u201d on the PC once, then get chapters from your PC once on your home Wi-Fi so this phone learns the PC's Tailscale address"
            : "your PC didn't answer on the home Wi-Fi or through Tailscale (" + p.away + "). Check that Tailscale is on on this phone and that the PC is on and awake");
    }

    /** Why nothing can be copied while a backup reads. */
    static String onlyOnMain(String main, String backup) {
        return "the audiobooks are only on " + main + ", your main PC, and it didn't answer. Turn it on (or resume Loudbook there) and try again. "
            + backup + " can read aloud, but doesn't have them";
    }

    /** Is the PC there at that address and does it still know this phone? Learns its Tailscale address on the way. */
    private static boolean answers(PcStore store, PcPick.Pc p, PcLink l, int timeoutMs) {
        if (l.host.isEmpty()) return false;
        try {
            PcLink.Health h = l.health(timeoutMs);
            if (!h.away.isEmpty()) store.update(p.fp, x -> x.away.equals(h.away) ? x : x.withAway(h.away));
            return true;
        } catch (Exception e) {
            Log.i(TAG, "PC: no answer at " + l.host + " (" + e.getMessage() + ")");
            return false;
        }
    }
}
