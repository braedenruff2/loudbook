package com.loudbook.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The paired PCs in the phone's settings. The main PC stays in the keys it has always had (so the pairing from before
 * there could be several still works), and the backups follow in "pcBackups".
 */
final class PcStore implements PcPick.Keep {
    private final SharedPreferences p;
    PcStore(SharedPreferences prefs) { p = prefs; }
    PcStore(Context c) { this(c.getSharedPreferences("lb", Context.MODE_PRIVATE)); }

    @Override public List<PcPick.Pc> load() {
        synchronized (PcStore.class) {
            List<PcPick.Pc> out = new ArrayList<>();
            String token = p.getString("pcToken", "");
            if (token.isEmpty()) return out;
            String host = p.getString("pcHost", ""), away = p.getString("pcAway", "");
            String home = p.getString("pcHome", host.equals(away) || PcPick.tailscale(host) ? "" : host);
            out.add(new PcPick.Pc(p.getString("pcFp", ""), token, p.getString("pcName", ""), host, p.getInt("pcPort", PcLink.PORT), home, away, p.getBoolean("pcHeard", false)));
            out.addAll(PcPick.decode(p.getString("pcBackups", "")));
            return out;
        }
    }

    @Override public void update(String fp, UnaryOperator<PcPick.Pc> f) {
        synchronized (PcStore.class) {
            List<PcPick.Pc> l = load();
            for (int i = 0; i < l.size(); i++) if (l.get(i).fp.equals(fp)) {
                PcPick.Pc n = f.apply(l.get(i));
                if (n != l.get(i)) { l.set(i, n); save(l); }
                return;
            }
        }
    }

    void save(List<PcPick.Pc> l) {
        synchronized (PcStore.class) {
            SharedPreferences.Editor e = p.edit();
            if (l.isEmpty()) for (String k : new String[]{"pcToken", "pcFp", "pcHost", "pcPort", "pcName", "pcAway", "pcHome", "pcHeard", "pcBackups"}) e.remove(k);
            else {
                PcPick.Pc m = l.get(0);
                e.putString("pcFp", m.fp).putString("pcToken", m.token).putString("pcName", m.name).putString("pcHost", m.host).putInt("pcPort", m.port)
                 .putString("pcHome", m.home).putString("pcAway", m.away).putBoolean("pcHeard", m.heard)
                 .putString("pcBackups", PcPick.encode(l.subList(1, l.size())));
            }
            e.apply();
        }
    }

    /** Pairs one more PC, or one of these again. */
    void paired(PcPick.Pc n) { synchronized (PcStore.class) { save(PcPick.withPaired(load(), n)); } }
    void remove(String fp) { synchronized (PcStore.class) { List<PcPick.Pc> l = load(); l.removeIf(x -> x.fp.equals(fp)); save(l); } }
    void makeMain(String fp) {
        synchronized (PcStore.class) {
            List<PcPick.Pc> l = load();
            for (int i = 0; i < l.size(); i++) if (l.get(i).fp.equals(fp)) { save(PcPick.makeFirst(l, i)); return; }
        }
    }
}
