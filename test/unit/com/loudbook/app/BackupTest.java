package com.loudbook.app;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

/** The backup file (BackupFile): what goes in, that it comes back the same, and that a bad file is refused. */
public class BackupTest {
    static int bad = 0;
    static void ok(boolean b, String what) { if (!b) { bad++; System.out.println("FAILED: " + what); } }
    static void refused(byte[] f, String why, String what) {
        try { BackupFile.check(new ByteArrayInputStream(f), null); ok(false, what + ": taken"); }
        catch (IOException e) { ok(e.getMessage() != null && e.getMessage().contains(why), what + ": " + e.getMessage()); }
        catch (RuntimeException e) { ok(false, what + ": " + e); }
    }
    static File put(File root, String path, byte[] b) throws IOException {
        File f = new File(root, path); f.getParentFile().mkdirs(); Files.write(f.toPath(), b); return f;
    }
    static byte[] zip(String... nameText) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            for (int i = 0; i < nameText.length; i += 2) { z.putNextEntry(new ZipEntry(nameText[i])); z.write(nameText[i + 1].getBytes("UTF-8")); z.closeEntry(); }
        }
        return b.toByteArray();
    }

    public static void main(String[] a) throws Exception {
        Map<String, Object> s = new HashMap<>();
        s.put("pos:https://x.test/a?b=1&c=\u00e9", 42); s.put("posText:https://x.test/a", "He said:\t\"hi\"\nand + % left \ud83d\ude00");
        s.put("bookAt:A Book, Vol. 2", "0001 - X.json|3.5"); s.put("bookPausedAt:A Book", 1790000000000L);
        s.put("speed", 2.55f); s.put("tidy", false); s.put("open:Voice", true); s.put("shelf", "[{\"url\":\"u\"}]"); s.put("fixes", "");
        s.put("booksCopied", new HashSet<>(Arrays.asList("B/1.mp3|10", "B/2, x.mp3|20", ""))); s.put("newsSeenItems", new HashSet<String>());
        s.put("pcVoice", "v"); s.put("gemExact", true);
        Map<String, Object> keep = new TreeMap<>(s);
        String[] secret = {"cloudKey", "homeKey", "pcToken", "pcFp", "pcHost", "pcAway", "pcHome", "pcName", "pcBackups", "voiceProfile", "newApiKey", "someToken", "aPassword", "pcSomethingNew", "gemTrail", "cmdOk:x"};
        for (String k : secret) s.put(k, "SECRET-" + k);
        s.put("pcPort", 1); s.put("cloudOn", true); s.put("voiceCmds", true);

        File root = Files.createTempDirectory("lb").toFile(), to = Files.createTempDirectory("lb2").toFile();
        byte[] big = new byte[300_000]; new Random(1).nextBytes(big);
        put(root, "books/A B\u00f6ok/0001 - X.json", "{}".getBytes()); put(root, "books/A B\u00f6ok/0002.text.json", new byte[0]);
        put(root, "books/A B\u00f6ok/0003.json.part", big);
        put(root, "made/aa.m4a", big); put(root, "made/aa.json", "{1}".getBytes());
        put(root, "made/bb.m4a", big); put(root, "made/cc.json", "{2}".getBytes()); put(root, "made/dd.part.m4a", big);
        put(root, "speed/x.mp3", big); put(root, "kindle-last.txt", big);
        SortedMap<String, File> files = BackupFile.gather(root);
        ok(files.keySet().equals(new TreeSet<>(Arrays.asList("books/A B\u00f6ok/0001 - X.json", "books/A B\u00f6ok/0002.text.json", "made/aa.json", "made/aa.m4a"))), "files chosen: " + files.keySet());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BackupFile.Info w = BackupFile.write(out, s, files, "test", 123L, null);
        byte[] f = out.toByteArray();
        BackupFile.Info r = BackupFile.check(new ByteArrayInputStream(f), null);
        ok(r.settings.equals(keep), "settings come back the same: " + r.settings);
        ok(r.files == 4 && r.files == w.files && r.bytes == w.bytes && r.bytes == 300_005, "counts " + r.files + " " + r.bytes);
        ok(r.made == 123L && r.version.equals("test") && r.places() == 2, "about, places " + r.places());
        StringBuilder all = new StringBuilder();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(f))) { byte[] b = new byte[9999]; while (z.getNextEntry() != null) for (int n; (n = z.read(b)) > 0; ) all.append(new String(b, 0, n, "ISO-8859-1")); }
        ok(!all.toString().contains("SECRET"), "no password, pairing or voice in the file");

        // restored: the same bytes, one already there left alone, no half files
        put(to, "books/A B\u00f6ok/0001 - X.json", "mine".getBytes());
        BackupFile.extract(new ByteArrayInputStream(f), p -> { File x = new File(to, p); return x.exists() ? null : x; }, null);
        ok(Arrays.equals(Files.readAllBytes(new File(to, "made/aa.m4a").toPath()), big), "the sound is the same");
        ok(new String(Files.readAllBytes(new File(to, "books/A B\u00f6ok/0001 - X.json").toPath())).equals("mine"), "a file there already stays");
        ok(BackupFile.gather(to).size() == 4 && new File(to, "made").list().length == 2, "all files there");

        // folders that can't be looked into are never taken for empty ones
        for (File r0 : new File[]{null, new File(root, "nowhere")}) try { BackupFile.gather(r0); ok(false, "no storage: taken for empty"); } catch (IOException e) { ok(e.getMessage().contains("see its files"), "no storage: " + e.getMessage()); }
        File odd = Files.createTempDirectory("lb3").toFile();
        ok(BackupFile.gather(odd).isEmpty(), "a phone with no books yet is fine");
        put(odd, "books", new byte[1]);       // (there, but its list can't be had: a file here, no permission on a phone)
        try { BackupFile.gather(odd); ok(false, "a closed folder: taken for empty"); } catch (IOException e) { ok(e.getMessage().contains("\"books\""), "a closed folder: " + e.getMessage()); }

        // bad files
        for (int cut : new int[]{1, 30, 200, f.length / 2, f.length * 9 / 10}) refused(Arrays.copyOf(f, cut), "", "cut at " + cut);
        int end = new String(f, "ISO-8859-1").indexOf("end.txt") - 30;
        refused(Arrays.copyOf(f, end), "", "cut just before its end mark");
        for (int at : new int[]{f.length / 3, f.length / 2}) { byte[] g = f.clone(); g[at] ^= 0x55; refused(g, "damaged", "a byte changed at " + at); }
        refused("hello".getBytes(), "isn't a Loudbook backup", "a text file");
        refused(zip("x.txt", "y"), "isn't a Loudbook backup", "another zip");
        String ab = "loudbook-backup 1\nmade 1\nversion t\n";
        refused(zip("about.txt", "loudbook-backup 2\nmade 1\n", "settings.txt", "", "end.txt", "files 0\nbytes 0\n"), "newer Loudbook", "a newer backup");
        refused(zip("about.txt", ab, "settings.txt", ""), "isn't complete", "no end");
        refused(zip("about.txt", ab, "settings.txt", "", "end.txt", "files 1\nbytes 0\n"), "isn't complete", "a file missing");
        refused(zip("about.txt", ab, "settings.txt", "i\tspeed\tabc\n", "end.txt", "files 0\nbytes 0\n"), "can't be read", "a broken number");
        refused(zip("about.txt", ab, "settings.txt", "s\tx\t%zz\n", "end.txt", "files 0\nbytes 0\n"), "can't be read", "a broken text");
        for (String p : new String[]{"../evil", "books/../evil", "books/../../evil", "books/b/../x", "books/b/c/d", "made/", "made/..\\x", "other/x", "/made/x"})
            refused(zip("about.txt", ab, "settings.txt", "", "files/" + p, "z", "end.txt", "files 1\nbytes 1\n"), "odd name", "path " + p);
        // (a password in a hand-made file isn't taken either)
        ok(BackupFile.check(new ByteArrayInputStream(zip("about.txt", ab, "settings.txt", "s\tpcToken\tx\ns\tfixes\tok\n", "end.txt", "files 0\nbytes 0\n")), null).settings.keySet().equals(Collections.singleton("fixes")), "only kept settings are read");
        if (bad > 0) { System.out.println(bad + " failed"); System.exit(1); }
        System.out.println("BackupTest: all passed");
    }
}
