package com.loudbook.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.io.IOException;

/**
 * Finds the paired PC wherever the phone is, for copying files from it (audiobook chapters, Kindle books): its last
 * address first, then a new address on the home Wi-Fi (found by its fingerprint), then its Tailscale address away from
 * home. The address that answered is kept, so the next request goes straight there. (Before, copying used only the last
 * address, so away from home it got nothing unless the PC voice had switched to Tailscale first.)
 */
final class PcReach {
    static final String TAG = "Loudbook";

    private PcReach() { }

    /** A link to the PC that just answered. Runs on a background thread (up to about 15 seconds when nothing answers). */
    static PcLink reach(Context ctx) throws IOException {
        SharedPreferences p = ctx.getSharedPreferences("lb", Context.MODE_PRIVATE);
        String token = p.getString("pcToken", ""), fp = p.getString("pcFp", ""), host = p.getString("pcHost", "");
        int port = p.getInt("pcPort", PcLink.PORT);
        if (token.isEmpty()) throw new IOException("pair with your PC first (\u2699 Settings \u203a PC voice \u203a Pair with my PC)");
        // 1. where it was last
        PcLink l = new PcLink(host, port, fp, token);
        if (answers(p, l, 4000)) return l;
        // 2. on the home Wi-Fi at a new address
        for (PcLink.Found f : PcLink.discover(1200)) {
            if (f.fp == null || !f.fp.equals(fp) || f.host.equals(host) && f.port == port) continue;
            l = new PcLink(f.host, f.port, fp, token);
            if (answers(p, l, 4000)) {
                p.edit().putString("pcHost", f.host).putInt("pcPort", f.port).apply();
                Log.i(TAG, "PC moved to " + f.host);
                return l;
            }
        }
        // 3. away from home: through Tailscale (on, on this phone and the PC)
        String away = p.getString("pcAway", "");
        if (!away.isEmpty() && !away.equals(host)) {
            l = new PcLink(away, port, fp, token);
            if (answers(p, l, 8000)) {
                p.edit().putString("pcHost", away).apply();
                Log.i(TAG, "PC reached through Tailscale at " + away);
                return l;
            }
        }
        throw new IOException(away.isEmpty()
            ? "your PC didn't answer. Away from home it's reached through Tailscale, but this phone doesn't know the PC's Tailscale address yet: run \u201cUse PC voice away from home.bat\u201d on the PC once, then get chapters from your PC once on your home Wi-Fi so this phone learns the PC's Tailscale address"
            : "your PC didn't answer on the home Wi-Fi or through Tailscale (" + away + "). Check that Tailscale is on on this phone and that the PC is on and awake");
    }

    /** Is the PC there at that address and does it still know this phone? Learns its Tailscale address on the way. */
    private static boolean answers(SharedPreferences p, PcLink l, int timeoutMs) {
        if (l.host.isEmpty()) return false;
        try {
            PcLink.Health h = l.health(timeoutMs);
            if (!h.away.isEmpty() && !h.away.equals(p.getString("pcAway", ""))) p.edit().putString("pcAway", h.away).apply();
            return true;
        } catch (Exception e) {
            Log.i(TAG, "PC: no answer at " + l.host + " (" + e.getMessage() + ")");
            return false;
        }
    }
}
