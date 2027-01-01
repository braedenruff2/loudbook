package com.loudbook.app;

import java.io.*;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;

/**
 * The backup file itself (a zip), with nothing of Android in it, so test/unit's BackupTest covers it: what may go in,
 * how settings are written, and the check that a file is whole before anything is restored from it.
 *
 *   about.txt      "loudbook-backup 1", when it was made, by which version
 *   settings.txt   one setting per line: type, name, value (names and values %-encoded)
 *   files/...      books/<book>/<file> and made/<file>
 *   end.txt        how many files and bytes came before it: a file cut short has no end, or the wrong one
 */
final class BackupFile {
    static final int FORMAT = 1;
    private static final String ABOUT = "about.txt", SETTINGS = "settings.txt", FILES = "files/", END = "end.txt";

    interface Progress { void at(int files, long bytes) throws IOException; }
    /** Where a restored file goes, or null to leave it out (it's on the phone already). */
    interface Target { File file(String path) throws IOException; }

    static final class Info {
        int format, files; long made, bytes; String version = "";
        final Set<String> names = new HashSet<>();
        Map<String, Object> settings = new TreeMap<>();
        /** Chapters with a saved place. */
        int places() { int n = 0; for (String k : settings.keySet()) if (k.startsWith("pos:") || k.startsWith("bookAt:")) n++; return n; }
    }

    // ---------------------------------------------------------------- which settings go in

    private static final Set<String> PC_OK = new HashSet<>(Arrays.asList("pcEngine", "pcVoice"));
    private static final Set<String> GEM_OK = new HashSet<>(Arrays.asList("gemExact", "gemFill", "gemBackfill", "gemPrefetch"));
    private static final Set<String> NOT = new HashSet<>(Arrays.asList(
        "cloudKey", "cloudOn", "homeKey",                                   // passwords and what needs them
        "voiceCmds", "voiceProfile", "voiceThreshold",                      // his voice, learned on this phone
        "askedNotif", "exitSeen", "error", "checked", "aacShift"));         // about this phone, not about him

    /** Places, stories and settings; never passwords, PC pairings or his voice. Checked on the way in and on the way out. */
    static boolean keep(String key) {
        if (key == null || key.isEmpty() || NOT.contains(key)) return false;
        if (key.indexOf(':') > 0 && !key.startsWith("cmd") && !key.startsWith("gem")) return true;   // (pos:<address>, bookAt:<book>, open:...)
        if (key.startsWith("pc")) return PC_OK.contains(key);
        if (key.startsWith("gem")) return GEM_OK.contains(key);
        if (key.startsWith("cmd")) return false;
        String k = key.toLowerCase(Locale.ROOT);                            // (a password setting added later stays out by its name)
        return !(k.contains("key") || k.contains("token") || k.contains("secret") || k.contains("password"));
    }

    // ---------------------------------------------------------------- settings as text

    private static String enc(String s) throws IOException { return URLEncoder.encode(s, "UTF-8"); }
    private static String dec(String s) throws IOException { return URLDecoder.decode(s, "UTF-8"); }

    static String settingsText(Map<String, ?> all) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, ?> e : new TreeMap<String, Object>(all).entrySet()) {
            Object v = e.getValue();
            if (!keep(e.getKey()) || v == null) continue;
            String t, s;
            if (v instanceof String) { t = "s"; s = enc((String) v); }
            else if (v instanceof Integer) { t = "i"; s = v.toString(); }
            else if (v instanceof Long) { t = "l"; s = v.toString(); }
            else if (v instanceof Float) { t = "f"; s = v.toString(); }
            else if (v instanceof Boolean) { t = "b"; s = v.toString(); }
            else if (v instanceof Set) {
                t = "S";
                StringBuilder x = new StringBuilder();
                for (Object o : new TreeSet<Object>((Set<?>) v)) x.append(x.length() > 0 ? "," : "").append('=').append(enc(o.toString()));
                s = x.toString();
            } else continue;
            b.append(t).append('\t').append(enc(e.getKey())).append('\t').append(s).append('\n');
        }
        return b.toString();
    }

    static Map<String, Object> settingsFrom(String text) throws IOException {
        Map<String, Object> out = new TreeMap<>();
        for (String line : text.split("\n")) {
            if (line.isEmpty()) continue;
            String[] p = line.split("\t", -1);
            if (p.length != 3) throw new IOException("a setting in it can't be read");
            try {
                String k = dec(p[1]), v = p[2];
                if (!keep(k)) continue;
                switch (p[0]) {
                    case "s": out.put(k, dec(v)); break;
                    case "i": out.put(k, Integer.valueOf(v)); break;
                    case "l": out.put(k, Long.valueOf(v)); break;
                    case "f": out.put(k, Float.valueOf(v)); break;
                    case "b": out.put(k, Boolean.valueOf(v)); break;
                    case "S":
                        Set<String> set = new HashSet<>();
                        if (!v.isEmpty()) for (String x : v.split(",")) set.add(dec(x.substring(1)));
                        out.put(k, set); break;
                    default: throw new IOException("a setting in it can't be read");
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException e) { throw new IOException("a setting in it can't be read"); }
        }
        return out;
    }

    // ---------------------------------------------------------------- writing

    /** Only books/<book>/<file> and made/<file>: nothing in a backup reaches outside those folders. */
    static boolean safePath(String p) {
        String[] s = p.split("/", -1);
        if (!(s.length == 3 && s[0].equals("books") || s.length == 2 && s[0].equals("made"))) return false;
        for (String x : s) if (x.isEmpty() || x.equals(".") || x.equals("..") || x.indexOf('\\') >= 0 || x.indexOf('\0') >= 0) return false;
        return true;
    }

    /** The files worth keeping under Loudbook's own folder (path -> file): whole ones only, no half copies. */
    static SortedMap<String, File> gather(File root) throws IOException {
        if (root == null || !root.isDirectory()) throw new IOException("the phone isn't letting Loudbook see its files right now");
        SortedMap<String, File> out = new TreeMap<>();
        for (File b : list(new File(root, "books"))) {
            if (b.isDirectory()) for (File f : list(b)) add(out, "books/" + b.getName() + "/" + f.getName(), f);
        }
        for (File f : list(new File(root, "made"))) {
            String n = f.getName(), other = n.endsWith(".m4a") ? n.substring(0, n.length() - 4) + ".json" : n.endsWith(".json") ? n.substring(0, n.length() - 5) + ".m4a" : null;
            if (other != null && new File(f.getParentFile(), other).isFile()) add(out, "made/" + n, f);   // (the sound and its timings, or neither)
        }
        return out;
    }
    /** A folder that is there but can't be looked into stops the backup: it was saved without its books, and said it was fine. */
    private static File[] list(File dir) throws IOException {
        File[] fs = dir.listFiles();
        if (fs != null) return fs;
        if (dir.exists() || listed(dir)) throw new IOException("the phone isn't letting Loudbook see its \"" + dir.getName() + "\" folder right now");
        return new File[0];
    }
    private static boolean listed(File dir) throws IOException {
        String[] up = dir.getParentFile().list();
        if (up == null) throw new IOException("the phone isn't letting Loudbook see its files right now");
        return java.util.Arrays.asList(up).contains(dir.getName());
    }
    private static void add(Map<String, File> out, String path, File f) {
        if (f.isFile() && !f.getName().contains(".part") && safePath(path)) out.put(path, f);
    }

    static Info write(OutputStream to, Map<String, ?> settings, SortedMap<String, File> files, String version, long now, Progress p) throws IOException {
        Info r = new Info();
        r.made = now; r.version = version; r.format = FORMAT;
        ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(to, 1 << 16));
        z.setLevel(Deflater.BEST_SPEED);
        text(z, ABOUT, "loudbook-backup " + FORMAT + "\nmade " + now + "\nversion " + version + "\n");
        String st = settingsText(settings);
        r.settings = settingsFrom(st);
        text(z, SETTINGS, st);
        byte[] buf = new byte[1 << 16];
        for (Map.Entry<String, File> e : files.entrySet()) {
            try (InputStream in = new FileInputStream(e.getValue())) {
                z.putNextEntry(new ZipEntry(FILES + e.getKey()));
                for (int n; (n = in.read(buf)) > 0; ) { z.write(buf, 0, n); r.bytes += n; if (p != null) p.at(r.files, r.bytes); }
                z.closeEntry();
            }
            r.files++;
            r.names.add(e.getKey());
        }
        text(z, END, "files " + r.files + "\nbytes " + r.bytes + "\n");
        z.finish();
        z.flush();
        return r;
    }
    private static void text(ZipOutputStream z, String name, String s) throws IOException {
        z.putNextEntry(new ZipEntry(name)); z.write(s.getBytes(StandardCharsets.UTF_8)); z.closeEntry();
    }

    // ---------------------------------------------------------------- reading

    /** Reads the whole file and returns what's in it, or says why it can't be used. Nothing is saved. */
    static Info check(InputStream from, Progress p) throws IOException { return read(from, null, p); }

    /** Saves the files where target says. Call check first: this one writes as it reads. */
    static Info extract(InputStream from, Target target, Progress p) throws IOException { return read(from, target, p); }

    private static Info read(InputStream from, Target target, Progress p) throws IOException {
        Info r = new Info();
        boolean about = false, settings = false, end = false;
        byte[] buf = new byte[1 << 16];
        try {
            ZipInputStream z = new ZipInputStream(new BufferedInputStream(from, 1 << 16));
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                String n = e.getName();
                if (!about) {                                                // (always first)
                    if (!n.equals(ABOUT)) throw new IOException("this isn't a Loudbook backup");
                    Map<String, String> a = lines(small(z, buf));
                    r.format = (int) num(a.get("loudbook-backup"));
                    r.made = num(a.get("made"));
                    r.version = a.containsKey("version") ? a.get("version") : "";
                    if (r.format > FORMAT) throw new IOException("it was made by a newer Loudbook: update Loudbook first");
                    about = true;
                } else if (end) throw new IOException("the file is damaged");
                else if (n.equals(SETTINGS)) { r.settings = settingsFrom(small(z, buf)); settings = true; }
                else if (n.equals(END)) {
                    Map<String, String> a = lines(small(z, buf));
                    if (num(a.get("files")) != r.files || num(a.get("bytes")) != r.bytes) throw new IOException("the file isn't complete");
                    end = true;
                } else if (n.startsWith(FILES)) {
                    String path = n.substring(FILES.length());
                    if (!safePath(path) || !r.names.add(path)) throw new IOException("the file has an odd name in it");
                    File to = target == null ? null : target.file(path), part = null;
                    OutputStream out = null;
                    try {
                        if (to != null) {
                            File dir = to.getParentFile();
                            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("the phone wouldn't make a folder");
                            part = new File(dir, to.getName() + ".part");
                            out = new BufferedOutputStream(new FileOutputStream(part), 1 << 16);
                        }
                        for (int k; (k = z.read(buf)) > 0; ) { if (out != null) out.write(buf, 0, k); r.bytes += k; if (p != null) p.at(r.files, r.bytes); }
                        if (out != null) { out.close(); out = null; if (to.exists() && !to.delete() || !part.renameTo(to)) throw new IOException("the phone wouldn't save a file"); }
                        part = null;
                    } finally {
                        if (out != null) try { out.close(); } catch (IOException ignored) { }
                        if (part != null) part.delete();
                    }
                    r.files++;
                } else throw new IOException("the file has an odd name in it");
            }
        } catch (ZipException | EOFException e) { throw new IOException("the file is damaged or incomplete", e); }
        catch (IllegalArgumentException e) { throw new IOException("the file is damaged", e); }   // (a name that isn't text)
        if (!about) throw new IOException("this isn't a Loudbook backup");
        if (!settings || !end) throw new IOException("the file isn't complete");
        return r;
    }

    private static String small(InputStream in, byte[] buf) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int n; (n = in.read(buf)) > 0; ) { b.write(buf, 0, n); if (b.size() > 64 << 20) throw new IOException("the file is damaged"); }
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }
    private static Map<String, String> lines(String s) {
        Map<String, String> m = new HashMap<>();
        for (String l : s.split("\n")) { int i = l.indexOf(' '); if (i > 0) m.put(l.substring(0, i), l.substring(i + 1)); }
        return m;
    }
    private static long num(String s) throws IOException {
        try { return Long.parseLong(s); } catch (NumberFormatException e) { throw new IOException("the file is damaged"); }
    }
}
