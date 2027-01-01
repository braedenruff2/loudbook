package com.loudbook.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.util.Log;
import java.io.*;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Back up and Restore (Settings): places, stories, settings, the books' text and the chapters made on this phone, in one
 * file kept where he chooses. The recordings copied from the PC (MP3s) aren't in it: they're in the phone's Audiobooks
 * folder and on the PC. All of it runs on a background thread. (BackupFile is the file itself.)
 */
final class Backup {
    static final String TAG = "Loudbook";
    /** A file is being chosen, saved or restored: an update mustn't close Loudbook now. */
    static volatile boolean busy;
    static volatile boolean cancel;

    interface Line { void say(String s); }

    static File root(Context c) { return c.getExternalFilesDir(null); }
    private static File undoFile(Context c) { return new File(c.getFilesDir(), "before-restore.zip"); }
    static boolean canUndo(Context c) { return undoFile(c).isFile(); }

    static String mb(long b) { return b >= 1_000_000_000 ? String.format(Locale.US, "%.1f GB", b / 1e9) : Math.max(1, Math.round(b / 1e6)) + " MB"; }
    static String about(BackupFile.Info i) {
        Set<String> books = new HashSet<>(); int made = 0;
        for (String n : i.names) { if (n.startsWith("books/")) books.add(n.split("/")[1]); else if (n.endsWith(".m4a")) made++; }
        return i.places() + (i.places() == 1 ? " saved place, " : " saved places, ") + books.size() + (books.size() == 1 ? " book" : " books") + ", " + made + (made == 1 ? " chapter" : " chapters") + " made on the phone (" + mb(i.bytes) + ")";
    }

    /** Said with "Backup saved" when he has had books here and none of their text was found (deleted, or not seen). */
    static String warning(BackupFile.Info i) {
        for (String n : i.names) if (n.startsWith("books/")) return "";
        boolean had = i.settings.containsKey("bookLast");
        Object c = i.settings.get("booksCopied");
        if (c instanceof Set && !((Set<?>) c).isEmpty()) had = true;
        return had ? "\n\nNo books were found to save, though you\u2019ve had some here. If your books still show in Audiobooks, don\u2019t rely on this backup: try again." : "";
    }

    private static BackupFile.Progress progress(Line l, String what, long total) {
        final long[] last = {0};
        return (files, bytes) -> {
            if (cancel) throw new InterruptedIOException("stopped");
            long now = System.currentTimeMillis();
            if (now - last[0] < 300) return;
            last[0] = now;
            l.say(what + " " + mb(bytes) + (total > 0 ? " of " + mb(total) : "") + "\u2026");
        };
    }

    /** Writes the backup, then reads it all back from where it was saved. */
    static BackupFile.Info save(Context c, Uri to, Line l) throws Exception {
        SharedPreferences prefs = c.getSharedPreferences("lb", Context.MODE_PRIVATE);
        SortedMap<String, File> files = BackupFile.gather(root(c));
        Log.i(TAG, "backup: " + files.size() + " files to save; storage " + android.os.Environment.getExternalStorageState());
        long total = 0;
        for (File f : files.values()) total += f.length();
        BackupFile.Info w, r;
        try (OutputStream out = open(c, to)) {
            w = BackupFile.write(out, prefs.getAll(), files, BuildInfo.VERSION, System.currentTimeMillis(), progress(l, "Saving", total));
        }
        try (InputStream in = in(c, to)) { r = BackupFile.check(in, progress(l, "Checking", total)); }
        if (r.files != w.files || r.bytes != w.bytes || !r.settings.equals(w.settings)) throw new IOException("what was saved isn't what was read back");
        Log.i(TAG, "backup saved and checked: " + r.files + " files, " + r.bytes + " bytes, " + r.settings.size() + " settings");
        return r;
    }
    private static OutputStream open(Context c, Uri to) throws IOException {
        OutputStream o = null;
        try { o = c.getContentResolver().openOutputStream(to, "wt"); }       // (over an older, longer backup)
        catch (Exception e) { Log.i(TAG, "backup: no \"wt\" there: " + e); }
        if (o == null) o = c.getContentResolver().openOutputStream(to);
        if (o == null) throw new IOException("the file couldn't be opened");
        return o;
    }
    private static InputStream in(Context c, Uri from) throws IOException {
        InputStream i = c.getContentResolver().openInputStream(from);
        if (i == null) throw new IOException("the file couldn't be opened");
        return i;
    }

    static BackupFile.Info check(Context c, Uri from, Line l) throws Exception {
        try (InputStream in = in(c, from)) { return BackupFile.check(in, progress(l, "Checking", 0)); }
    }

    /**
     * Puts a checked backup back. Files already on the phone stay as they are; places and settings in the backup replace
     * the phone's (the phone's own are kept first, for Undo), and ones only the phone has stay. Loudbook must be started
     * again straight after, or the open chapter saves its old place over the restored one.
     */
    static void restore(Context c, Uri from, BackupFile.Info checked, Line l) throws Exception {
        final File root = root(c);
        if (root == null) throw new IOException("the phone's storage isn't there");
        if (root.getUsableSpace() < checked.bytes + 50_000_000L) throw new IOException("there isn't enough room: it needs " + mb(checked.bytes + 50_000_000L));
        // (a chapter's sound and timings belong together: both of the phone's, or both of the backup's)
        final Set<String> pairs = new HashSet<>();
        for (String p : BackupFile.gather(root).keySet()) if (p.startsWith("made/")) pairs.add(p.substring(0, p.lastIndexOf('.')));
        BackupFile.Info r;
        try (InputStream in = in(c, from)) {
            r = BackupFile.extract(in, path -> {
                File f = new File(root, path);
                if (!path.startsWith("made/")) return f.exists() ? null : f;
                return pairs.contains(path.substring(0, path.lastIndexOf('.'))) ? null : f;
            }, progress(l, "Restoring", checked.bytes));
        }
        if (r.files != checked.files || r.bytes != checked.bytes) throw new IOException("the file changed while it was read");
        SharedPreferences prefs = c.getSharedPreferences("lb", Context.MODE_PRIVATE);
        File undo = undoFile(c), part = new File(undo.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(part)) {
            BackupFile.write(out, prefs.getAll(), new TreeMap<>(), BuildInfo.VERSION, System.currentTimeMillis(), null);
        }
        if (undo.exists() && !undo.delete() || !part.renameTo(undo)) throw new IOException("the phone wouldn't keep a copy of its places");
        apply(prefs, r.settings, false);
        Log.i(TAG, "backup restored: " + r.files + " files, " + r.settings.size() + " settings");
    }

    /** The places and settings from just before the last restore (files it added stay). */
    static void undo(Context c) throws Exception {
        BackupFile.Info i;
        try (InputStream in = new FileInputStream(undoFile(c))) { i = BackupFile.check(in, null); }
        apply(c.getSharedPreferences("lb", Context.MODE_PRIVATE), i.settings, true);
        undoFile(c).delete();
    }

    private static void apply(SharedPreferences prefs, Map<String, Object> from, boolean exactly) throws IOException {
        synchronized (NewChapters.SHELF) {
            Map<String, ?> have = prefs.getAll();
            SharedPreferences.Editor e = prefs.edit();
            if (exactly) for (String k : have.keySet()) if (BackupFile.keep(k) && !from.containsKey(k)) e.remove(k);
            for (Map.Entry<String, Object> x : from.entrySet()) {
                String k = x.getKey(); Object v = x.getValue(), old = have.get(k);
                // (a setting of another kind than the phone's own would crash whatever reads it)
                if (old != null && !(old instanceof Set && v instanceof Set) && old.getClass() != v.getClass()) continue;
                if (!exactly && k.equals("shelf")) v = shelf((String) v, old == null ? "[]" : (String) old);
                if (v instanceof String) e.putString(k, (String) v);
                else if (v instanceof Integer) e.putInt(k, (Integer) v);
                else if (v instanceof Long) e.putLong(k, (Long) v);
                else if (v instanceof Float) e.putFloat(k, (Float) v);
                else if (v instanceof Boolean) e.putBoolean(k, (Boolean) v);
                else if (v instanceof Set) { Set<String> s = new HashSet<>(); for (Object o : (Set<?>) v) s.add(o.toString()); e.putStringSet(k, s); }
            }
            if (!e.commit()) throw new IOException("the phone wouldn't save the settings");
        }
    }

    /** "Your stories" from both, the backup's entry for a story in both, newest first, eight at most (as ReaderService.shelve). */
    private static String shelf(String backup, String phone) {
        try {
            List<JSONObject> all = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (String s : new String[]{backup, phone}) {
                JSONArray a = new JSONArray(s);
                for (int i = 0; i < a.length(); i++) {
                    JSONObject o = a.getJSONObject(i);
                    if (seen.add(o.optString("site") + "\n" + o.optString("fiction"))) all.add(o);
                }
            }
            Collections.sort(all, (a, b) -> Long.compare(b.optLong("at"), a.optLong("at")));
            JSONArray out = new JSONArray();
            for (int i = 0; i < all.size() && i < 8; i++) out.put(all.get(i));
            return out.toString();
        } catch (Exception e) { Log.w(TAG, "backup: stories", e); return backup; }
    }
}
