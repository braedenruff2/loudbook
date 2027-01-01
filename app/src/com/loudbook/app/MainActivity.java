package com.loudbook.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The screen: a browser for the fiction sites with a player underneath. The page script
 * (assets/web/loudbook.js, shared with the Chrome extension) finds the chapter; the
 * ReaderService reads it aloud and asks this screen to open the next chapter when one ends.
 */
public class MainActivity extends Activity implements ReaderService.Listener {
    static final String TAG = "Loudbook";
    static final String HOME = "file:///android_asset/web/home.html";
    /** The audiobooks the PC recorded, with their text (BookPlayer plays them). */
    static final String BOOKS = "file:///android_asset/web/book.html";
    static final int C_BG = 0xFF14120F, C_PANEL = 0xFF1E1B17, C_LINE = 0xFF2E2A24, C_INK = 0xFFEDE6DA,
        C_DIM = 0xFFA79E90, C_AMBER = 0xFFE8AA46, C_RED = 0xFFE0735F;

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private WebView web;
    /** The page shown when its renderer went away: opened again in the screen made anew. */
    private static String reopenAfterGone;
    private boolean webGone;
    /** The page shown has finished loading (onPageFinished since the last onPageStarted). */
    private boolean pageLoaded;
    private EditText address;
    private TextView storyText, chapterText, nowText, statusText, speedBtn;
    private android.widget.ImageView playBtn;
    private Button readThisBtn, updateBtn;
    /** "Highlight out of step?": move it on or back a sentence while Gemini reads (the recording is re-cut to match). */
    private LinearLayout nudgeRow;
    private String pageWarned = "";
    private ReaderService svc;
    private String pageJs;
    private Chapter pageChapter;           // the chapter on screen (may differ from the one playing)
    private String awaitingTurn = null;    // we're opening this URL because the chapter ended
    private final java.util.ArrayDeque<String> seenPages = new java.util.ArrayDeque<>();   // chapters read on this screen lately
    private void seen(String u) { if (u == null) return; seenPages.remove(u); seenPages.addLast(u); while (seenPages.size() > 8) seenPages.removeFirst(); }
    private boolean resumeAfterTurn = true;
    private long stepPausedAt = -1;         // (the pause chapterStep made, so the new chapter doesn't take it as his)
    private float lastTouchX, lastTouchY;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((ReaderService.LocalBinder) b).service();
            svc.setListener(MainActivity.this);
            if (readingMode || svc.isQuiet()) svc.setQuiet(readingMode);   // (left while not connected: the service stayed quiet)
            svc.setAppVisible(visible);
            runSelfTest();
            speedBtn.setText(fmtSpeed(svc.speed()));
            if (pageChapter != null && svc.chapter() == null) offer(pageChapter);
            if (pendingText != null) { svc.readText(pendingTitle, pendingText); pendingText = null; }
        }
        @Override public void onServiceDisconnected(ComponentName n) { svc = null; }
    };

    // ---------------------------------------------------------------- setup
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        installCrashCatcher();
        prefs = getSharedPreferences("lb", MODE_PRIVATE);
        homeKey = prefs.getString("homeKey", "");
        if (homeKey.isEmpty()) {
            byte[] r = new byte[12];
            new java.security.SecureRandom().nextBytes(r);
            StringBuilder k = new StringBuilder();
            for (byte b : r) k.append(String.format("%02x", b));
            homeKey = k.toString();
            prefs.edit().putString("homeKey", homeKey).apply();
        }
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_PANEL);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        pageJs = readAsset("web/loudbook.js");
        setContentView(buildUi());
        setupWeb();
        if (prefs.getBoolean("readingMode", false)) setReadingMode(true);
        ReaderService.start(this);
        NewChapters.schedule(this);
        bindService(new Intent(this, ReaderService.class), conn, BIND_AUTO_CREATE);
        // (not the share or link that first opened Loudbook again: Android hands that same intent back when it's reopened from
        // Recents or brought back after being closed in the background, and the shared text was read out again from the start)
        Intent first = getIntent();
        boolean again = state != null || (first != null && (first.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0);
        if (again && first != null && first.getAction() != null && !Intent.ACTION_MAIN.equals(first.getAction()))
            Log.i("LoudbookTest", "opened again with its first intent (" + first.getAction() + "): not handled again");
        String gone = reopenAfterGone; reopenAfterGone = null;
        if (gone != null && gone.startsWith("http")) web.loadUrl(gone);
        else if (gone != null || again || !handleIntent(first)) {
            if (state != null && gone == null) web.restoreState(state); else web.loadUrl(homeUrl());
        }
        showLastCrash();
        showBackupNote();
        if (VoiceCommands.crashedLastTime(this))
            main.postDelayed(() -> onStatus("Voice commands closed Loudbook while starting, so they're off for now. An update will fix it.", true), 1500);
    }

    // If the app ever crashes, the next launch shows what happened, with a Copy button, so it can
    // be sent to whoever is fixing it.
    private void installCrashCatcher() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        final java.io.File f = new java.io.File(getFilesDir(), "last-crash.txt");
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try (java.io.PrintWriter w = new java.io.PrintWriter(f)) {
                w.println("Loudbook " + BuildInfo.VERSION + " on Android " + Build.VERSION.RELEASE + " (" + Build.MANUFACTURER + " " + Build.MODEL + ")");
                e.printStackTrace(w);
            } catch (Exception ignored) { }
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
    /**
     * Android's own record of how Loudbook last ended. Catches what the Java crash catcher can't:
     * crashes in native code (the voice engines), being killed for memory, or quitting from native.
     */
    private String lastNativeExit() {
        if (Build.VERSION.SDK_INT < 30) return null;
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            java.util.List<android.app.ApplicationExitInfo> l = am.getHistoricalProcessExitReasons(getPackageName(), 0, 10);
            long seen = prefs.getLong("exitSeen", 0);
            long since = seen > 0 ? seen : System.currentTimeMillis() - 3 * 24 * 3600_000L;   // first time: the last few days
            if (!l.isEmpty()) prefs.edit().putLong("exitSeen", l.get(0).getTimestamp()).apply();
            android.app.ApplicationExitInfo x = null;
            for (android.app.ApplicationExitInfo e : l) {                    // newest first: the latest bad ending
                if (e.getTimestamp() <= since) break;
                int r = e.getReason();
                if (r == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE || r == android.app.ApplicationExitInfo.REASON_SIGNALED
                    || r == android.app.ApplicationExitInfo.REASON_ANR || r == android.app.ApplicationExitInfo.REASON_LOW_MEMORY
                    || r == android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                    || (r == android.app.ApplicationExitInfo.REASON_EXIT_SELF && e.getStatus() != 0)) { x = e; break; }
            }
            if (x == null) return null;
            int r = x.getReason();
            StringBuilder sb = new StringBuilder();
            String[] names = {"unknown", "exit self", "signaled", "low memory", "crash", "native crash", "ANR", "init failure", "permission change",
                "excessive resource use", "user requested", "user stopped", "dependency died", "other", "freezer", "package state", "package updated"};
            sb.append("Loudbook ").append(BuildInfo.VERSION).append(" on Android ").append(Build.VERSION.RELEASE).append(" (")
              .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(")\n")
              .append("Ended: ").append(r < names.length ? names[r] : String.valueOf(r)).append(", status ").append(x.getStatus())
              .append(", ").append(String.valueOf(x.getDescription())).append(", ")
              .append(android.text.format.DateFormat.format("MMM d HH:mm", x.getTimestamp())).append("\n");
            try (java.io.InputStream in = x.getTraceInputStream()) {
                if (in != null) {
                    // the native trace is binary; its readable parts (libraries, functions, the abort message) are what matter
                    byte[] all = readAllBytes(in, 400_000);
                    StringBuilder run = new StringBuilder(); int lines = 0;
                    for (byte b : all) {
                        char ch = (char) (b & 0xff);
                        if (ch >= 32 && ch < 127) run.append(ch);
                        else { if (run.length() >= 6 && lines < 120) { sb.append(run).append('\n'); lines++; } run.setLength(0); }
                    }
                }
            }
            return sb.toString();
        } catch (Throwable t) { return null; }
    }
    private static byte[] readAllBytes(java.io.InputStream in, int max) throws java.io.IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[8192]; int n;
        while ((n = in.read(b)) > 0 && out.size() < max) out.write(b, 0, n);
        return out.toByteArray();
    }

    private void showLastCrash() {
        java.io.File f = new java.io.File(getFilesDir(), "last-crash.txt");
        String text;
        String nat = lastNativeExit();
        if (!f.exists()) {
            if (nat == null) return;
            text = nat;
        } else {
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n);
                text = out.toString("UTF-8");
            } catch (Exception e) { text = String.valueOf(e); }
            f.delete();
        }
        final String report = text;
        TextView t = text(12, C_INK, false);
        t.setText(report); t.setTextIsSelectable(true); t.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView sv = new ScrollView(this); sv.addView(t);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Loudbook stopped last time")
            .setView(sv)
            .setPositiveButton("Copy", (d, w) -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Loudbook crash", report));
            })
            .setNegativeButton("Close", null)
            .show();
    }

    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); handleIntent(intent); }

    @Override protected void onSaveInstanceState(Bundle out) { super.onSaveInstanceState(out); if (!webGone) web.saveState(out); }

    // ---------------------------------------------------------------- updates
    private boolean visible = false;
    @Override protected void onStart() { super.onStart(); visible = true; if (svc != null) svc.setAppVisible(true); main.post(follow); }

    // While reading, the mark on the page moves through the piece being read with the voice: the sentence in it, and the word.
    private int followAt = -1, followK = -1;
    private final Runnable follow = new Runnable() { @Override public void run() {
        main.removeCallbacks(this);
        if (!visible) return;
        main.postDelayed(this, 90);
        if (svc == null || web == null || !svc.isPlaying() || svc.isPaused()) return;
        float[] n = svc.now();
        Chapter ch = svc.chapter();
        if (n == null || ch == null || "kindle".equals(ch.site)) return;
        int i = (int) n[0];
        if (i < 0 || i >= ch.size() || ch.chunks.get(i).block < 0) return;
        String cur = web.getUrl();
        if (cur == null || !ch.url.equals(cur)) return;
        int k = Math.round(n[1] * 400);
        if (i == followAt && k == followK) return;
        followAt = i; followK = k;
        web.evaluateJavascript("window.LB && LB.progress && LB.progress(" + n[1] + "," + i + ")", null);
    } };

    @Override protected void onResume() {
        super.onResume();
        refreshUpdate();
        Updater.check(getApplicationContext(), false, () -> main.post(this::refreshUpdate));
    }

    /** Leaving the app with nothing playing is the moment to swap in a waiting update. */
    @Override protected void onStop() {
        if (readingMode && movedByHim) { main.removeCallbacks(trackTop); trackTop.run(); }
        super.onStop();
        visible = false;
        if (svc != null) svc.setAppVisible(false);
        // (not while the service isn't bound yet either: whether it's reading isn't known)
        boolean reading = svc == null || svc.holdsUpdate();
        // (off the main thread: install copies the whole APK into the installer's session)
        if (!reading && !Backup.busy && !isChangingConfigurations() && Updater.readyCode(this) > 0 && Updater.mayInstall(this)) {
            final android.content.Context app = getApplicationContext();
            new Thread(() -> Updater.install(app), "lb-update-install").start();
        }
    }

    private void refreshUpdate() {
        if (updateBtn == null) return;
        int code = Updater.readyCode(this);
        if (code == 0) { updateBtn.setVisibility(View.GONE); return; }
        updateBtn.setVisibility(View.VISIBLE);
        if (!Updater.mayInstall(this)) {
            updateBtn.setText("Update " + Updater.readyName(this) + " is ready. Tap, then allow Loudbook to install its updates (one time).");
            updateBtn.setOnClickListener(v -> {
                try { startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName()))); }
                catch (Exception e) { onStatus("Allow it in Settings › Apps › Loudbook › Install unknown apps.", true); }
            });
        } else {
            updateBtn.setText("Update " + Updater.readyName(this) + " is ready — tap to restart into it (it also installs by itself when you leave the app).");
            updateBtn.setOnClickListener(v -> {
                if (svc != null && svc.isPlaying() && !svc.isPaused()) svc.pause();
                // (off the main thread: install copies the whole file, and waits for the copy onStop may be making)
                android.content.Context app = getApplicationContext();
                new Thread(() -> { if (!Updater.install(app)) main.post(() -> onStatus("The update couldn't start: " + Updater.lastError(app), true)); }, "lb-update-install").start();
            });
        }
    }

    @Override protected void onDestroy() {
        if (svc != null) svc.setListener(null);
        unbindService(conn);
        // (reading goes on in the service: this screen's pages, timers and page answers mustn't, or they reach the service
        // from a closed screen, and the browsers' pages and ads ran on)
        svc = null;
        main.removeCallbacksAndMessages(null);
        for (WebView w : new WebView[]{web, pre}) {
            if (w == null) continue;
            try {
                w.stopLoading(); w.removeJavascriptInterface("LoudbookNative");
                if (w.getParent() instanceof android.view.ViewGroup) ((android.view.ViewGroup) w.getParent()).removeView(w);
                w.destroy();
            } catch (Exception ignored) { }
        }
        pre = null;
        super.onDestroy();
    }

    // A link shared from Chrome ("Share > Loudbook") or opened with Loudbook.
    private String pendingText, pendingTitle;

    private boolean handleIntent(Intent i) {
        if (i == null) return false;
        String url = null;
        if (Intent.ACTION_SEND.equals(i.getAction())) {
            // (styled text shared from some apps is a CharSequence, not a String: getStringExtra gave null and nothing happened)
            CharSequence sharedCs = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
            String shared = sharedCs == null ? null : sharedCs.toString();
            url = firstUrl(shared);
            // text shared from any app (an article, a passage, notes): read it out. A link with a
            // line or two around it is still opened as a page.
            String rest = shared == null ? "" : (url == null ? shared : shared.replace(url, "")).trim();
            if (rest.length() > 200 || (url == null && rest.length() > 0)) {
                String title = i.getStringExtra(Intent.EXTRA_SUBJECT);
                if (title == null || title.trim().isEmpty()) title = "Shared text";
                if (svc != null) svc.readText(title, rest);
                else { pendingTitle = title; pendingText = rest; }
                // (a cold start from shared text: the browser shows the start page meanwhile, it was left blank)
                if (web.getUrl() == null) web.loadUrl(homeUrl());
                return true;
            }
        }
        else if (Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) url = i.getData().toString();
        if (i.getBooleanExtra("dual", false)) prefs.edit().putBoolean("dualVoice", true).apply();             // (tests)
        if (KindleService.testBuild() && i.hasExtra("gemhost")) {
            // (the emulator test: Gemini against a stand-in Google on the test runner)
            String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
            prefs.edit().putBoolean("cloudOn", true).putString("cloudKey", "test-key").putString("gemHost", i.getStringExtra("gemhost"))
                .putString("gemNoStream", i.getBooleanExtra("gemwhole", false) ? today : "").putBoolean("gemFill", i.getBooleanExtra("gemfill", false))
                .putLong("gemRetryAt", 0).remove("gemStreamOk").apply();     // (each part of the test as a new day)
            CloudVoice.HOST = i.getStringExtra("gemhost");
            if (svc != null) svc.cloudChanged();
        }
        if (KindleService.testBuild() && i.getBooleanExtra("pausedlong", false) && svc != null) { i.removeExtra("pausedlong"); svc.testPausedLong(); return true; }   // (chapter-test)
        if (KindleService.testBuild() && i.getBooleanExtra("audiofail", false) && svc != null) { i.removeExtra("audiofail"); svc.testAudioFail(); }   // (chapter-test)
        if (KindleService.testBuild() && i.getBooleanExtra("whichvoice", false)) {   // (chapter-test: what "Voice" by the title says)
            i.removeExtra("whichvoice");
            Log.i("LoudbookTest", "which voice: " + (svc != null ? svc.voiceReport().replace('\n', '|') : "no service"));
            return true;
        }
        if (KindleService.testBuild() && i.getBooleanExtra("nextch", false)) { i.removeExtra("nextch"); Log.i("LoudbookTest", "test: next chapter button"); chapterStep(true); return true; }   // (chapter-test)
        if (KindleService.testBuild() && i.hasExtra("bookplay")) {
            // (chapter-test: a fake two-chapter audiobook pushed into Loudbook's files, played from its first chapter)
            String bk = i.getStringExtra("bookplay"); i.removeExtra("bookplay");
            java.util.List<Books.Chapter> cs = Books.chapters(this, bk);
            Log.i("LoudbookTest", "book: test book \"" + bk + "\" has " + cs.size() + " chapters, " + Books.audioHere(this, bk).size() + " recordings");
            if (!cs.isEmpty()) {
                if (i.getBooleanExtra("booksleepend", false)) { i.removeExtra("booksleepend"); BookPlayer.setSleep(0, true); }
                if (i.getBooleanExtra("bookresumelong", false)) {
                    // (chapter-test: left 3 s into chapter 1 two minutes ago, the player closed meanwhile; play where it was
                    //  left goes back a little first, Rewind)
                    i.removeExtra("bookresumelong");
                    android.content.SharedPreferences lp = getSharedPreferences("lb", MODE_PRIVATE);
                    Books.saveSpot(lp, bk, cs.get(0).json, 3.0);
                    lp.edit().putLong("bookPausedAt:" + bk, System.currentTimeMillis() - 120_000).commit();
                    Log.i("LoudbookTest", "test: book left at 3 s two minutes ago");
                    BookPlayer.play(getApplicationContext(), bk, 0, -1);
                } else BookPlayer.play(getApplicationContext(), bk, 0, 0);
                web.loadUrl(booksUrl() + "&b=" + Uri.encode(bk) + "&f=" + Uri.encode(cs.get(0).json));
            }
            return true;
        }
        if (KindleService.testBuild() && i.hasExtra("decodetest")) {
            // (chapter-test: how fast the phone unpacks a long recording, as a PC chapter's is before its sentences play)
            String[] names = i.getStringExtra("decodetest").split(","); i.removeExtra("decodetest");
            android.content.Context ctx = getApplicationContext();
            new Thread(() -> {
                for (String n : names) {
                    java.io.File f = new java.io.File(ctx.getExternalFilesDir(null), "speed/" + n.trim());
                    Log.i("LoudbookTest", "decode speed " + n.trim() + ": " + BookAudio.speedTest(ctx, f));
                }
                Log.i("LoudbookTest", "decode speed: done");
            }, "lb-decodetest").start();
            return true;
        }
        if (KindleService.testBuild() && i.hasExtra("bookahead") && svc != null) {
            // (chapter-test: "Make audio now" on a text book pushed into Loudbook's files; when the job ends, the Audiobooks
            //  list as the page gets it, to check each chapter now says "made on phone")
            String bk = i.getStringExtra("bookahead"); i.removeExtra("bookahead");
            java.util.List<String> urls = new java.util.ArrayList<>();
            for (Books.Chapter c : Books.chapters(this, bk)) if (Books.isText(c)) urls.add(BookPages.url(bk, c.json));
            Log.i("LoudbookTest", "ahead test: \"" + bk + "\" has " + urls.size() + " text chapters");
            svc.ahead.book(bk, urls);
            ReaderService s = svc;
            new Thread(() -> {
                long end = System.currentTimeMillis() + 300_000;
                try { Thread.sleep(3000); while (s.ahead.busy() && System.currentTimeMillis() < end) Thread.sleep(1000); }
                catch (InterruptedException e) { return; }
                Log.i("LoudbookTest", "ahead test: job " + (s.ahead.busy() ? "still busy" : "ended") + ": " + s.ahead.line());
                Log.i("LoudbookTest", "ahead test: list " + Books.listJson(getApplicationContext(), prefs));
            }, "lb-ahead-test").start();
            return true;
        }
        if (i.getBooleanExtra("openBooks", false)) { i.removeExtra("openBooks"); web.loadUrl(booksUrl()); return true; }   // (the audiobook's notification)
        if (i.getBooleanExtra("home", false)) { i.removeExtra("home"); web.loadUrl(homeUrl()); return true; }      // (screenshots in CI)
        if (i.getBooleanExtra("settings", false)) { i.removeExtra("settings"); settingsWhenReady(8); }   // (screenshots in CI)
        if (url == null) return false;
        go(url);
        if (i.getBooleanExtra("play", false)) askResume(url);     // "open and read" (used by the tests)
        return true;
    }

    private static String firstUrl(String s) {
        if (s == null) return null;
        Matcher m = Pattern.compile("https?://\\S+").matcher(s);
        if (!m.find()) return null;
        // (a link at the end of a sentence or in brackets: "... (https://site/chapter/456)." opened ".../456).")
        String u = m.group();
        while (u.length() > 8 && ".,;:!?)]}'\"\u201d\u2019>".indexOf(u.charAt(u.length() - 1)) >= 0) {
            char c = u.charAt(u.length() - 1);
            if (c == ')' && u.indexOf('(') >= 0 && u.lastIndexOf('(') > u.indexOf("://")) break;    // (a wiki-style "Foo_(bar)" keeps it)
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    private void go(String typed) {
        String u = typed.trim();
        if (u.isEmpty()) return;
        if (!u.matches("(?i)^[a-z]+://.*")) u = u.contains(".") && !u.contains(" ") ? "https://" + u
            : "https://www.royalroad.com/fictions/search?title=" + Uri.encode(u);
        // (web pages only: "javascript://..." from another app's intent ran in the page shown, the start page included,
        //  which could read its key and call everything the start page can)
        String scheme = Uri.parse(u).getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) { Log.w(TAG, "not opened (not a web page): " + u); return; }
        web.loadUrl(u);
        hideKeyboard();
    }

    /** A link to something that isn't a web page: the app for it, or the page's own fallback (intent://...;S.browser_fallback_url). */
    private void openOutside(Uri u) {
        try {
            Intent i = "intent".equals(u.getScheme()) ? Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) : new Intent(Intent.ACTION_VIEW, u);
            i.addCategory(Intent.CATEGORY_BROWSABLE);
            i.setComponent(null); i.setSelector(null);
            String fallback = i.getStringExtra("browser_fallback_url");
            try { startActivity(i); }
            catch (android.content.ActivityNotFoundException e) {
                if (fallback != null && (fallback.startsWith("https://") || fallback.startsWith("http://"))) web.loadUrl(fallback);
                else android.widget.Toast.makeText(this, "No app on this phone opens that link.", android.widget.Toast.LENGTH_SHORT).show();
            }
        } catch (Exception e) { Log.w(TAG, "link " + u, e); }
    }

    // ---------------------------------------------------------------- the browser
    private void setupWeb() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        web.setBackgroundColor(C_BG);
        web.addJavascriptInterface(new Bridge(), "LoudbookNative");
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                String scheme = r.getUrl().getScheme();
                if ("http".equals(scheme) || "https".equals(scheme) || "file".equals(scheme)) return false;
                if (r.isForMainFrame() && r.hasGesture()) openOutside(r.getUrl());   // (mailto:, intent://, an app's link: was nothing at all)
                return true;
            }
            // (the page's renderer was killed (low memory, an ad page) or crashed: Android closed all of Loudbook with it,
            //  reading included. The screen is made again on the same page; reading goes on in the service)
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                Log.w(TAG, "the page's renderer went away (" + (d.didCrash() ? "crashed" : "killed for memory") + "): screen made again");
                reopenAfterGone = v.getUrl();
                webGone = true;
                if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
                main.post(MainActivity.this::recreate);
                return true;
            }
            // (a chapter of a book from the PC, made here from its text: BookPages)
            @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return BookPages.intercept(getApplicationContext(), r);
            }
            @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap icon) {
                address.setText(url.startsWith("file:") ? "" : url);
                // (the audiobook page has its own controls: the reader's would play something else)
                if (playerPanel != null) playerPanel.setVisibility(url.startsWith(BOOKS) || readingMode ? View.GONE : View.VISIBLE);
                pageChapter = null;
                pageLoaded = false;
                readThisBtn.setVisibility(View.GONE);
            }
            @Override public void onPageFinished(WebView v, String url) { pageLoaded = true; inject(url); }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, android.webkit.WebResourceError e) {
                // the chapter being read didn't load (no signal): its text, read ahead, is shown instead
                // of the browser's error page, so it can still be followed and highlighted. (The error
                // page was read as the chapter: "its words weren't found on the page", chapter-test 2026-10-31)
                if (!r.isForMainFrame()) return;
                String u = r.getUrl().toString(), why = String.valueOf(e.getDescription());
                if (why.contains("ABORTED")) return;                  // (a load stopped for another: not a failure)
                main.post(() -> showOffline(u, why));
            }
            @Override public void doUpdateVisitedHistory(WebView v, String url, boolean reload) {
                // sites that change chapter without a page load (history.pushState)
                // (only once the page has loaded: this also comes at the start of every ordinary load, and the page read
                //  1.2 s in on a slow connection was half there: a cut-short chapter read, or "couldn't find the text")
                if (!reload && url.startsWith("http") && (pageChapter == null || !url.equals(pageChapter.url))) main.postDelayed(() -> {
                    String now = web.getUrl();
                    if (pageLoaded && now != null && (pageChapter == null || !now.equals(pageChapter.url))) inject(now);
                }, 1200);
            }
        });
        // (reading mode: the place he scrolls to is kept, once the page has stood still for a moment)
        // (only his own scrolling, a finger or a fling after it: not the page placed at his sentence, nor the text made
        //  bigger: the top line then can end the sentence before his, and each reopening went back one sentence)
        web.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            if (!readingMode || android.os.SystemClock.uptimeMillis() - touchAt > 4000) return;
            movedByHim = true;
            main.removeCallbacks(trackTop); main.postDelayed(trackTop, 1200);
        });
        // long-press a paragraph: read from there
        web.setOnTouchListener((v, e) -> { touchAt = android.os.SystemClock.uptimeMillis(); if (e.getAction() == MotionEvent.ACTION_DOWN) { lastTouchX = e.getX(); lastTouchY = e.getY(); } return false; });
        web.setOnLongClickListener(v -> {
            // (reading mode: a long press while scrolling does nothing: no reading from there, no text selected)
            if (readingMode) return true;
            final Chapter pc = pageChapter;              // (it can be cleared before the page answers: that was a crash)
            if (pc == null) return false;
            float d = getResources().getDisplayMetrics().density;
            web.evaluateJavascript("window.LB ? (LB.blockInfo ? LB.blockInfo(" + (lastTouchX / d) + "," + (lastTouchY / d) + ") : JSON.stringify({i: LB.blockAt(" + (lastTouchX / d) + "," + (lastTouchY / d) + "), text: ''})) : '{\"i\":-1}'", r -> {
                int block; String para;
                try { JSONObject o = new JSONObject(new org.json.JSONArray("[" + r + "]").getString(0)); block = o.optInt("i", -1); para = o.optString("text", ""); }
                catch (Exception e) { return; }
                if (block < 0 || svc == null) return;
                // the sentence is found by the paragraph's text in the chapter that's playing: its copy
                // can come from another load of the page, numbered a little differently
                Chapter playing = svc.chapter();
                boolean same = playing != null && playing.url.equals(pc.url);
                Chapter c = same ? playing : pc;
                int i = c.firstOfParagraph(para, block);
                if (i < 0) return;
                if (!same) svc.setChapter(pc, i, true);
                else { svc.seek(i); if (!svc.isPlaying()) play(); }
            });
            return true;
        });
    }

    // ---------------------------------------------------------------- audiobooks from the PC (book.html)
    private volatile boolean copyBusy, kindleBusy;
    private volatile String copyLine = "", kindleLine = "";
    private volatile org.json.JSONArray kindleFiles = new org.json.JSONArray();
    private java.util.List<PcLink.BookFile> kindleOnPc = new java.util.ArrayList<>();

    private PcLink pcLinkFromPrefs() {
        java.util.List<PcPick.Pc> l = new PcStore(prefs).load();
        return l.isEmpty() ? null : l.get(0).link();
    }

    /** Copies the chapters the PC has finished (BookCopy), saying how it goes in copyLine. */
    void copyBooks() {
        if (copyBusy) return;
        PcLink l = pcLinkFromPrefs();
        if (l == null) { copyLine = "Pair with your PC first (\u2699 Settings \u203a PC voice \u203a Pair with my PC)."; return; }
        copyBusy = true;
        copyLine = "Asking your PC\u2026";
        new Thread(() -> {
            String r;
            try { r = BookCopy.copyAll(getApplicationContext(), PcReach.reach(getApplicationContext()), line -> copyLine = line); }
            catch (Exception e) { Log.w(TAG, "audiobooks", e); r = "Couldn't copy from your PC: " + e.getMessage() + ". Anything copied so far is kept."; }
            copyLine = r;
            copyBusy = false;
        }, "lb-books").start();
    }

    /** The Kindle books (EPUB) the PC has beside its audiobooks. */
    void listKindle() {
        if (kindleBusy) return;
        PcLink l = pcLinkFromPrefs();
        if (l == null) { kindleLine = "Pair with your PC first (\u2699 Settings \u203a PC voice \u203a Pair with my PC)."; return; }
        kindleBusy = true;
        kindleLine = "Asking your PC\u2026";
        new Thread(() -> {
            try {
                java.util.List<PcLink.BookFile> fs = BookCopy.kindleFiles(PcReach.reach(getApplicationContext()).books(15000, true));
                org.json.JSONArray a = new org.json.JSONArray();
                for (PcLink.BookFile f : fs)
                    a.put(new JSONObject().put("p", f.path).put("bytes", f.bytes).put("here", BookCopy.kindleHere(getApplicationContext(), f) != null)
                        .put("name", f.path.substring(f.path.indexOf('/') + 1).replaceFirst("(?i)\\.epub$", "")));
                kindleOnPc = fs;
                kindleFiles = a;
                kindleLine = fs.isEmpty() ? "Your PC has no Kindle books beside its audiobooks yet (it looks in the Whizzer Library download's Kindle folder)."
                    : "Tap a book: it's copied to this phone (Download \u203a Loudbook) and handed to the Kindle app (pick Kindle, or Send to Kindle).";
            } catch (Exception e) { Log.w(TAG, "kindle books", e); kindleLine = "Couldn't ask your PC: " + e.getMessage() + "."; }
            kindleBusy = false;
        }, "lb-kindle").start();
    }

    /** Copies one Kindle book here (once) and opens the share sheet to hand it to the Kindle app. */
    void sendKindle(String path) {
        if (kindleBusy) return;
        PcLink.BookFile f = null;
        for (PcLink.BookFile x : kindleOnPc) if (x.path.equals(path)) f = x;
        PcLink l = pcLinkFromPrefs();
        if (f == null || l == null) return;
        final PcLink.BookFile ff = f;
        kindleBusy = true;
        new Thread(() -> {
            try {
                Uri u = BookCopy.kindleCopy(getApplicationContext(), PcReach.reach(getApplicationContext()), ff, line -> kindleLine = line);
                kindleLine = "Pick Kindle (or Send to Kindle) to put it in your Kindle library. It's also in Download \u203a Loudbook.";
                try {
                    org.json.JSONArray a = kindleFiles;
                    for (int i = 0; i < a.length(); i++) if (a.getJSONObject(i).optString("p").equals(ff.path)) a.getJSONObject(i).put("here", true);
                } catch (Exception ignored) { }
                main.post(() -> {
                    Intent send = new Intent(Intent.ACTION_SEND).setType("application/epub+zip").putExtra(Intent.EXTRA_STREAM, u)
                        .putExtra(Intent.EXTRA_TITLE, ff.path.substring(ff.path.indexOf('/') + 1)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(android.content.ClipData.newRawUri("", u));
                    try { startActivity(Intent.createChooser(send, "Send to Kindle")); }
                    catch (Exception e) { kindleLine = "No app here takes it (" + e.getMessage() + "). Install Kindle, or open it from Download \u203a Loudbook."; }
                });
            } catch (Exception e) { Log.w(TAG, "kindle book", e); kindleLine = "Couldn't copy it: " + e.getMessage() + "."; }
            kindleBusy = false;
        }, "lb-kindle").start();
    }

    /** The chapter being read, from its copy read ahead, when its page can't be loaded. */
    private void showOffline(String url, String why) {
        if (url.equals(awaitingTurn)) {
            // (the next chapter, not read ahead: it can't be read without its page)
            awaitingTurn = null;
            onStatus("Couldn't open the next chapter (" + why + "). Check the connection, then press play.", true);
            if (svc != null) { svc.trail("page: the next chapter (" + url + ") couldn't be loaded: " + why); svc.pause(); }
            return;
        }
        Chapter c = svc != null ? svc.chapter() : null;
        if (c == null || !c.url.equals(url) || "kindle".equals(c.site) || c.chunks.isEmpty()) return;
        svc.trail("page: " + url + " couldn't be loaded (" + why + "): its text is shown from the copy read ahead");
        int max = -1;
        for (Chapter.Chunk k : c.chunks) max = Math.max(max, k.block);
        StringBuilder[] para = new StringBuilder[max + 1];
        for (Chapter.Chunk k : c.chunks) if (k.block >= 0) para[k.block] = para[k.block] == null ? new StringBuilder(k.text) : para[k.block].append(' ').append(k.text);
        StringBuilder h = new StringBuilder("<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">");
        // (bridge.js takes the paragraphs from here, numbered as the chapter's are)
        h.append("<meta name=\"loudbook-offline\" data-site=\"").append(TextUtils.htmlEncode(c.site == null ? "" : c.site))
            .append("\" data-fiction=\"").append(TextUtils.htmlEncode(c.fiction == null ? "" : c.fiction))
            .append("\" data-next=\"").append(TextUtils.htmlEncode(c.nextUrl == null ? "" : c.nextUrl))
            .append("\" data-prev=\"").append(TextUtils.htmlEncode(c.prevUrl == null ? "" : c.prevUrl)).append("\">");
        h.append("<title>").append(TextUtils.htmlEncode(c.title == null ? "" : c.title)).append("</title><style>")
            .append("body{background:#14120F;color:#EDE6DA;font:18px/1.6 sans-serif;margin:16px;overflow-wrap:break-word}")
            .append("h1{font-size:1.3em;line-height:1.3}.lb-note{opacity:.65;font-size:.85em}</style></head><body>");
        h.append("<p class=\"lb-note\">No connection: this is the chapter as it was read ahead.</p><h1>")
            .append(TextUtils.htmlEncode(c.title == null ? "" : c.title)).append("</h1>");
        for (StringBuilder p : para) h.append("<p data-lb-block>").append(p == null ? "" : TextUtils.htmlEncode(p.toString())).append("</p>");
        h.append("</body></html>");
        web.loadDataWithBaseURL(url, h.toString(), "text/html", "utf-8", url);
    }

    private void inject(String url) { inject(web, url); }
    private void inject(WebView web, String url) {
        if (url == null || !url.startsWith("http")) return;
        String fixes = prefs.getString("fixes", "");
        boolean tidy = prefs.getBoolean("tidy", true);
        web.evaluateJavascript(pageJs, null);
        web.evaluateJavascript("window.LB && LB.run(" + JSONObject.quote(fixes) + "," + tidy + ")", null);
    }

    /**
     * The start page's key: LoudbookNative is there for every page the browser opens, ads and all, and any of them could
     * call home() and read what he's been reading (the stories, chapters and addresses). The start page is opened with this
     * key after its # (homeUrl) and hands it back; other pages can't see it. (Checking the page shown instead raced: the
     * start page's script asks before the browser says the page has started, and got nothing on a cold start.)
     */
    private String homeKey = "";
    String homeUrl() { return HOME + "#k=" + homeKey; }
    String booksUrl() { return BOOKS + "#k=" + homeKey; }
    private boolean onStartPage(String key) { return key != null && !homeKey.isEmpty() && homeKey.equals(key); }

    /** Called from the page script. Runs on a WebView thread: hop to the main thread. */
    final class Bridge {
        @JavascriptInterface public void onChapter(String json) {
            main.post(() -> {
                try {
                    Chapter c = new Chapter(new JSONObject(json));
                    // (the bridge is in every frame, ads' included: an answer for another site than the page shown is dropped)
                    String shown = web == null ? null : web.getUrl();
                    String hs = shown == null ? null : Uri.parse(shown).getHost(), hc = c.url == null ? null : Uri.parse(c.url).getHost();
                    if (hs != null && hc != null && !hs.equalsIgnoreCase(hc)) { Log.w(TAG, "a chapter from another site's frame dropped: " + hc); return; }
                    gotChapter(c);
                }
                catch (Exception e) { Log.e(TAG, "chapter", e); onStatus("Couldn't read this page: " + e.getMessage(), true); }
            });
        }
        @JavascriptInterface public void onNoChapter(String json) {
            main.post(() -> {
                pageChapter = null;
                if (awaitingTurn != null) {
                    awaitingTurn = null;
                    onStatus("Couldn't find the text of the next chapter. Open it and press play.", true);
                    if (svc != null) svc.pause();
                }
                renderNow();
            });
        }
        /** For the start page: the last chapter, to carry on. */
        @JavascriptInterface public String home(String key) {
            if (!onStartPage(key)) { Log.w(TAG, "home() asked for by a page that isn't the start page"); return "{}"; }
            Log.i("LoudbookTest", "start page: last story " + (prefs.getString("lastUrl", "").isEmpty() ? "none" : "there"));
            try {
                return new JSONObject().put("lastUrl", prefs.getString("lastUrl", ""))
                    .put("lastTitle", prefs.getString("lastTitle", "")).put("lastFiction", prefs.getString("lastFiction", ""))
                    .put("lastPct", prefs.getInt("lastPct", 0)).put("shelf", new org.json.JSONArray(prefs.getString("shelf", "[]")))
                    .put("books", Books.list(getApplicationContext()).size()).put("paired", !prefs.getString("pcToken", "").isEmpty())
                    .put("news", newsToShow()).toString();
            } catch (Exception e) { return "{}"; }
        }
        @JavascriptInterface public void resume(String key, String url) { if (onStartPage(key)) main.post(() -> { askResume(url); web.loadUrl(url); }); }
        /** "What's new" was read: don't show it again until there's something newer. */
        @JavascriptInterface public void newsSeen(String key) {
            if (!onStartPage(key)) return;
            // (every change in the file: the ones shown and the older ones not shown, so none of them comes back)
            prefs.edit().putStringSet("newsSeenItems", News.allSeen(readAsset("web/new.txt"), prefs.getStringSet("newsSeenItems", new java.util.HashSet<>()))).apply();
        }
        // ---- the audiobook page (web/book.html, opened with the same key)
        @JavascriptInterface public String books(String key) { return onStartPage(key) ? Books.listJson(getApplicationContext(), prefs) : "[]"; }
        @JavascriptInterface public String chapter(String key, String book, String file) { return onStartPage(key) ? Books.chapterText(getApplicationContext(), book, file) : ""; }
        @JavascriptInterface public void bookPlay(String key, String book, int ch, double sec) {
            if (!onStartPage(key)) return;
            main.post(() -> {
                if (svc != null && svc.isPlaying() && !svc.isPaused()) svc.pause();   // (one voice at a time)
                askNotificationPermission();
                BookPlayer.play(getApplicationContext(), book, ch, sec);
            });
        }
        /** A book that comes as text (BookPages): its chapter opens in the reader and is read from where it was left. */
        @JavascriptInterface public void bookRead(String key, String book, String file) {
            if (!onStartPage(key) || !Books.safe(book) || !Books.safe(file)) return;
            main.post(() -> {
                BookPlayer.pauseIfPlaying();                                       // (one voice at a time)
                askNotificationPermission();
                String u = BookPages.url(book, file);
                Chapter cur = svc != null ? svc.chapter() : null;
                if (cur != null && cur.url.equals(u)) {                            // (already the one being read: carry on)
                    web.loadUrl(u);
                    if (!readingMode && (!svc.isPlaying() || svc.isPaused())) svc.play();
                    return;
                }
                askResume(u);
                web.loadUrl(u);
            });
        }
        /** Deletes a book (its recordings and text) from this phone; it isn't copied from the PC again. */
        @JavascriptInterface public String bookDelete(String key, String book) {
            if (!onStartPage(key)) return "";
            BookPlayer.pauseIfPlaying();
            // (making this book's audio stops first: it went on writing chapters for the deleted book)
            if (svc != null && book.equals(svc.ahead.bookName())) svc.ahead.cancel();
            int n = Books.delete(getApplicationContext(), prefs, book);
            return "Deleted " + book + " from this phone (" + n + " file" + (n == 1 ? "" : "s") + "). \u201cGet chapters from my PC\u201d brings it back while your PC still has it.";
        }
        /** Makes a whole book's audio ahead on this phone (AheadMaker), chapter by chapter, with the voice and speed set now. */
        @JavascriptInterface public void aheadBook(String key, String book) {
            if (!onStartPage(key) || !Books.safe(book)) return;
            // (the book's chapters are listed here, on the page's own thread: on the main thread a book of 1000+ chapter
            // files froze the screen)
            java.util.List<String> urls = new java.util.ArrayList<>();
            for (Books.Chapter c : Books.chapters(getApplicationContext(), book)) if (Books.isText(c)) urls.add(BookPages.url(book, c.json));
            main.post(() -> {
                if (svc == null) return;
                askNotificationPermission();
                svc.ahead.book(book, urls);
            });
        }
        @JavascriptInterface public void aheadStop(String key) { if (onStartPage(key) && svc != null) svc.ahead.cancel(); }
        @JavascriptInterface public String aheadState(String key) {
            if (!onStartPage(key) || svc == null) return "{}";
            try { return new JSONObject().put("busy", svc.ahead.busy()).put("line", svc.ahead.line()).put("book", svc.ahead.bookName()).toString(); }
            catch (Exception e) { return "{}"; }
        }
        @JavascriptInterface public void bookToggle(String key) {
            if (!onStartPage(key)) return;
            main.post(() -> {
                if (!BookPlayer.isPlaying() && svc != null && svc.isPlaying() && !svc.isPaused()) svc.pause();
                BookPlayer.toggle();
            });
        }
        @JavascriptInterface public void bookSeek(String key, double ms) { if (onStartPage(key)) BookPlayer.seekMs((long) ms); }
        @JavascriptInterface public void bookJump(String key, int ms) { if (onStartPage(key)) BookPlayer.jump(ms); }
        @JavascriptInterface public void bookSpeed(String key, double s) {
            if (!onStartPage(key)) return;
            prefs.edit().putFloat("bookSpeed", (float) s).apply();
            BookPlayer.setSpeed((float) s);
        }
        @JavascriptInterface public void bookSleep(String key, int minutes, boolean atChapterEnd) {
            if (onStartPage(key)) BookPlayer.setSleep(Math.max(0, Math.min(600, minutes)), atChapterEnd);
        }
        @JavascriptInterface public String bookState(String key) { return onStartPage(key) ? BookPlayer.state(getApplicationContext()) : "{}"; }
        @JavascriptInterface public void bookCopy(String key) { if (onStartPage(key)) main.post(MainActivity.this::copyBooks); }
        @JavascriptInterface public String copyState(String key) {
            if (!onStartPage(key)) return "{}";
            try { return new JSONObject().put("busy", copyBusy).put("line", copyLine).toString(); } catch (Exception e) { return "{}"; }
        }
        @JavascriptInterface public void kindleList(String key) { if (onStartPage(key)) main.post(MainActivity.this::listKindle); }
        @JavascriptInterface public void kindleSend(String key, String path) { if (onStartPage(key)) main.post(() -> sendKindle(path)); }
        @JavascriptInterface public String kindleState(String key) {
            if (!onStartPage(key)) return "{}";
            try { return new JSONObject().put("busy", kindleBusy).put("line", kindleLine).put("files", kindleFiles).toString(); } catch (Exception e) { return "{}"; }
        }
        /** Takes a story off "Your stories". */
        @JavascriptInterface public void forget(String key, String url) {
            if (!onStartPage(key)) return;
            main.post(() -> {
                synchronized (NewChapters.SHELF) { try {
                    org.json.JSONArray a = new org.json.JSONArray(prefs.getString("shelf", "[]")), b = new org.json.JSONArray();
                    for (int i = 0; i < a.length(); i++) if (!a.getJSONObject(i).optString("url").equals(url)) b.put(a.getJSONObject(i));
                    prefs.edit().putString("shelf", b.toString()).apply();
                } catch (Exception ignored) { } }
            });
        }
    }
    private String resumeOnLoad = null, resumeFrom;
    private long resumeAt;
    /** Read this address when it has loaded (or where it redirects to: see gotChapter). */
    private void askResume(String u) { resumeOnLoad = u; resumeAt = System.currentTimeMillis(); resumeFrom = web == null ? null : web.getUrl(); }
    private View playerPanel;

    private void gotChapter(Chapter ch) {
        // (the browser's own error page, read as if it were a chapter: "This site can't be reached")
        if (ch.url == null || !ch.url.startsWith("http")) return;
        // (a late answer from the chapter that just ended, as the next one opens: it would be read again from the start)
        if (awaitingTurn != null && svc != null && svc.chapter() != null && Chapter.fromPageBefore(ch.url, svc.chapter().url, awaitingTurn)) {
            Log.i("LoudbookTest", "page: an answer from the chapter just read ignored while the next one opens");
            return;
        }
        // (the same for any chapter shown here lately: previous then next quickly, or a re-run on another page, answered late
        // and was played as the next chapter)
        if (awaitingTurn != null && Chapter.fromAskedBefore(ch.url, seenPages, awaitingTurn)) {
            Log.i("LoudbookTest", "page: an answer from a page shown before ignored while the next one opens");
            return;
        }
        seen(ch.url);
        pageChapter = ch;
        if (awaitingTurn != null) {
            // the page we opened because the last chapter ended
            awaitingTurn = null;
            // (and not if he paused while the page loaded: it started reading anyway)
            // (the chapter buttons pause while the page loads: that pause isn't his, unless he paused again since)
            boolean userPaused = svc != null && svc.isPaused() && svc.pausedAt() != stepPausedAt;
            boolean go = resumeAfterTurn && !(svc != null && (svc.pendingPauseAfterTurn || userPaused));
            if (svc != null) { svc.pendingPauseAfterTurn = false; svc.setChapter(ch, 0, go); }
            if (!go) onStatus("Stopped at the end of the chapter. The next one is ready.", false);
            return;
        }
        // (the address asked for may redirect (http -> https, a new slug, an age check): the first chapter from the same site
        //  within a minute is it. Anything else, or later, isn't: it stayed set and a later visit started reading by itself)
        String asked = resumeOnLoad;
        if (asked != null && !ch.url.equals(asked)) {
            String ha = Uri.parse(asked).getHost(), hc = Uri.parse(ch.url).getHost();
            boolean same = ha != null && hc != null && ha.replaceFirst("^(www|m)\\.", "").equalsIgnoreCase(hc.replaceFirst("^(www|m)\\.", ""));
            if (ch.url.equals(resumeFrom)) asked = null;                  // (a late answer from the page it was asked on: still waiting)
            else if (same && System.currentTimeMillis() - resumeAt < 60_000) Log.i("LoudbookTest", "page: " + asked + " opened as " + ch.url + ": read as asked");
            else { resumeOnLoad = null; asked = null; }
        }
        if (asked != null) {
            resumeOnLoad = null;
            if (svc == null) return;
            int at = svc.savedPos(ch.url, ch);
            if (at <= 0 && !ch.url.equals(asked)) at = svc.savedPos(asked, ch);
            if (ch.size() > 0 && at >= ch.size()) {                    // read to the end last time
                if (ch.nextUrl != null) {                               // there's a chapter after it now: go on to that
                    onStatus("On to the next chapter\u2026", false);
                    askResume(ch.nextUrl);
                    web.loadUrl(ch.nextUrl);
                    return;
                }
                svc.setChapter(ch, ch.size() - 1, false);
                onStatus(ReaderService.caughtUpLine(ch), false);
                return;
            }
            svc.setChapter(ch, at, !readingMode);           // (reading mode: opened where it was left, not read aloud)
            return;
        }
        offer(ch);
    }

    /** A chapter opened by the reader. Take it over unless something else is playing. */
    private void offer(Chapter ch) {
        if (svc == null) return;
        Chapter cur = svc.chapter();
        if (cur != null && cur.url.equals(ch.url)) { onSpeaking(cur, svc.pos()); return; }
        if (svc.isPlaying() && !svc.isPaused()) { readThisBtn.setVisibility(View.VISIBLE); return; }
        int at = svc.savedPos(ch.url, ch);
        svc.setChapter(ch, at > 0 && at < ch.size() - 1 ? at : 0, false);
        if (at > 0) onStatus("Picking up where you left off.", false);
    }

    private String bookSpotUrl;

    // ---------------------------------------------------------------- ReaderService.Listener
    @Override public void onState(boolean playing, boolean busy) {
        playBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playBtn.setAlpha(busy ? 0.6f : 1f);
        showNudge();
    }

    @Override public void onSpeaking(Chapter ch, int pos) {
        // (a book from the PC read as text: the Audiobooks page's "Continue" goes to this chapter)
        if (BookPages.isBook(ch.url) && !ch.url.equals(bookSpotUrl)) {
            String[] bf = BookPages.parse(ch.url);
            if (bf != null) { Books.saveSpot(prefs, bf[0], bf[1], 0); bookSpotUrl = ch.url; }
        }
        storyText.setText(ch.fiction);
        chapterText.setText(ch.title);
        if (pos >= 0 && pos < ch.size()) nowText.setText(ch.chunks.get(pos).text);
        String cur = web.getUrl();
        // (shared text has no page of its own)
        if (cur != null && !ch.url.equals(cur) && svc != null && svc.isPlaying() && !"kindle".equals(ch.site) && !ch.url.startsWith("text:") && !(cur + "|" + ch.url).equals(pageWarned)) {
            pageWarned = cur + "|" + ch.url;
            svc.trail("page: the page shown (" + cur + ") isn't the chapter being read (" + ch.url + "): no highlight on it");
        }
        // (reading mode: the chapter opened is the one he's on now: "Continue" and reopening the app go to it, at his
        //  place, and the page opens there (unmarked); later places come from his scrolling, see trackTop)
        if (readingMode && svc != null && !ch.url.equals(placedUrl) && !"kindle".equals(ch.site) && !ch.url.startsWith("text:")
            && cur != null && ch.url.equals(cur) && pos < ch.size()) {
            placedUrl = ch.url;
            movedByHim = false;
            svc.saveProgress();
            Chapter.Chunk pc = ch.chunks.get(pos);
            if (pos > 0 && pc.block >= 0) web.evaluateJavascript("window.LB && LB.place && LB.place(" + pc.block + "," + JSONObject.quote(pc.text) + "," + ch.offsetInBlock(pos) + ")", null);
        }
        if (cur != null && ch.url.equals(cur) && pos < ch.size() && !readingMode) {
            Chapter.Chunk c = ch.chunks.get(pos);
            final int fpos = pos, fblock = c.block;
            // (the page says which paragraph it marked, and whether it found the sentence's words there, for the trail)
            if (c.block >= 0) web.evaluateJavascript("(function(){if(!window.LB)return '';var m=LB.highlight(" + c.block + "," + JSONObject.quote(c.text) + "," + ch.offsetInBlock(pos) + "," + pos
                + ");return (m?1:0)+','+(LB.at?LB.at():-2)+','+(LB.count?LB.count():-1);})()", r -> pageCheck(fpos, fblock, r));
            else web.evaluateJavascript("window.LB && LB.clear()", null);
        }
        if (svc != null) statusText.setTag(ch.minutesLeft(pos, svc.speed()) + " min left");
        showNudge();
        renderNow();
    }

    /** The page's answer to a highlight: anything unusual goes in the trail (Settings > Gemini timing). */
    private int pageUnread = -1;
    private void pageCheck(int pos, int block, String r) {
        if (svc == null || r == null) return;
        String v = r.replace("\"", "");
        String[] a = v.split(",");
        if (a.length < 2) { if (svc.isPlaying()) svc.trail("page: sentence " + pos + ": the page's reader script isn't there (no highlight)"); return; }
        boolean marked = a[0].equals("1");
        // (the page's script hasn't read the page yet: it's still loading, or the app is in the background,
        // where the page waits. Not "its words weren't found", chapter-test 2026-10-31)
        if (!marked && a.length >= 3 && a[2].trim().equals("0")) {
            if (pos != pageUnread) svc.trail("page: sentence " + pos + ": the page hasn't been read by its script yet (still loading, or the app is in the background): no highlight until it is");
            pageUnread = pos;
            return;
        }
        int at; try { at = Integer.parseInt(a[1].trim()); } catch (NumberFormatException e) { at = -2; }
        if (marked && (at == block || at == -2)) return;
        svc.trail("page: sentence " + pos + (at != block && at != -2 ? " found in paragraph " + at + " (its own number is " + block + ")" : "")
            + (marked ? "" : "; its words weren't found on the page, so only a paragraph is tinted"));
    }

    private void showNudge() {
        if (nudgeRow == null) return;
        boolean on = svc != null && svc.geminiNow();
        nudgeRow.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    @Override public void onStatus(String text, boolean error) {
        statusText.setText(TextUtils.isEmpty(text) ? (statusText.getTag() != null ? statusText.getTag().toString() : "") : text);
        statusText.setTextColor(error ? C_RED : C_DIM);
    }

    // Gemini records a chapter in one request, which takes a while: the next chapter is opened
    // quietly in a hidden browser near the end of this one, so its recording is ready in time.
    private WebView pre;
    @Override public void onPrefetch(String url) {
        if (pre == null) {
            pre = new WebView(this);
            WebSettings ps = pre.getSettings();
            ps.setJavaScriptEnabled(true);
            ps.setDomStorageEnabled(true);
            pre.addJavascriptInterface(new PreBridge(), "LoudbookNative");
            pre.setWebViewClient(new WebViewClient() {
                @Override public void onPageFinished(WebView v, String u) { if (u != null && u.startsWith("http")) inject(pre, u); }
                // (the hidden browser's renderer went away: dropped, made again for the next prefetch; Loudbook stays)
                @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                    Log.w(TAG, "the hidden browser's renderer went away");
                    if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
                    try { v.destroy(); } catch (Exception ignored) { }
                    if (pre == v) pre = null;
                    return true;
                }
                @Override public android.webkit.WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                    return BookPages.intercept(getApplicationContext(), r);
                }
            });
            pre.setAlpha(0f);
            ((ViewGroup) web.getParent()).addView(pre, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
        }
        pre.loadUrl(url);
    }
    final class PreBridge {
        @JavascriptInterface public void onChapter(String json) {
            main.post(() -> {
                try { Chapter c = new Chapter(new JSONObject(json)); if (svc != null) svc.cloudPrefetch(c); }
                catch (Exception e) { Log.w(TAG, "prefetch", e); }
                if (pre != null) pre.loadUrl("about:blank");
            });
        }
        @JavascriptInterface public void onNoChapter(String json) { }
        @JavascriptInterface public String home() { return "{}"; }
        @JavascriptInterface public void resume(String url) { }
    }

    @Override public void onNeedChapter(String url) {
        stepPausedAt = -1;
        awaitingTurn = url;
        resumeAfterTurn = true;
        web.loadUrl(url);
    }

    /** Reading started on the last story without the page open (play on the start page, the headphones): show it. */
    @Override public void onOpened(Chapter ch) {
        String cur = web.getUrl();
        if (cur == null || !cur.startsWith("http")) { awaitingTurn = null; web.loadUrl(ch.url); }
    }

    /** The service went on to the next chapter by itself: follow it, if the last one was on screen. */
    @Override public void onTurned(Chapter from, Chapter to) {
        String cur = web.getUrl();
        if (cur != null && (cur.equals(from.url) || (pageChapter != null && pageChapter.url.equals(from.url)))) {
            awaitingTurn = null;
            web.loadUrl(to.url);
        }
    }

    @Override public void onFinished(Chapter ch) { web.evaluateJavascript("window.LB && LB.clear()", null); }

    private void renderNow() {
        if (svc == null || svc.chapter() == null) {
            storyText.setText("");
            chapterText.setText(pageChapter != null ? pageChapter.title : "Open a chapter to begin");
            nowText.setText(pageChapter != null ? "Press play to start reading." : "Royal Road, AO3, Wattpad, FanFiction.net and more. Or share a chapter link to Loudbook from Chrome.");
        }
    }

    // ---------------------------------------------------------------- controls
    private void play() {
        if (svc == null) return;
        askNotificationPermission();
        if (svc.isPlaying() && !svc.isPaused()) { svc.pause(); return; }
        BookPlayer.pauseIfPlaying();                      // (one voice at a time)
        if (svc.chapter() == null && pageChapter != null) { svc.setChapter(pageChapter, 0, true); return; }
        svc.play();
    }

    private void chapterStep(boolean next) {
        Chapter ch = svc != null ? svc.chapter() : null;
        if (ch == null) ch = pageChapter;
        if (ch == null) return;
        String url = next ? ch.nextUrl : ch.prevUrl;
        if (url == null) { onStatus(next ? "No next chapter yet." : "No previous chapter.", false); return; }
        boolean was = svc != null && svc.isPlaying() && !svc.isPaused();
        // (its text loaded ahead: straight on to it, its first sentences maybe made already; the page follows (onTurned))
        if (next && svc != null && svc.chapter() != null && svc.turnNext(was)) { awaitingTurn = null; return; }
        if (svc != null) svc.pause();
        stepPausedAt = was ? svc.pausedAt() : -1;
        awaitingTurn = url;
        resumeAfterTurn = was;
        web.loadUrl(url);
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !prefs.getBoolean("askedNotif", false)) {
            prefs.edit().putBoolean("askedNotif", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_BACK) {
            if (readingMode) { setReadingMode(false); return true; }
            String u = web.getUrl();
            if (u != null && u.startsWith(HOME)) {
                // (the "What's new" window open: Back closes it and marks it seen, like Got it)
                web.evaluateJavascript("(function(){var n=document.getElementById('news');if(n&&!n.hidden){"
                    + "document.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));return 1}return 0})()",
                    r -> { if (!"1".equals(r)) backNow(); });
                return true;
            }
            backNow();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    private void backNow() {
        if (web.canGoBack()) { web.goBack(); return; }
        moveTaskToBack(true);           // keep reading in the background instead of closing
    }

    // ---------------------------------------------------------------- emulator checks (CI only)
    private void runSelfTest() {
        String t = getIntent() != null ? getIntent().getStringExtra("selftest") : null;
        if (t == null || svc == null) return;
        getIntent().removeExtra("selftest");
        if (t.contains("commands")) new Thread(() -> {
            SelfTest.commands(getApplicationContext(), svc.commands);
            if (t.contains("teach")) main.post(() -> { SelfTest.step("teach"); prefs.edit().putBoolean("voiceCmds", true).apply(); setUpCommands(true, () -> SelfTest.step("DONE teach")); });
        }, "lb-selftest").start();
    }

    // ---------------------------------------------------------------- PC voice pairing
    /** Finds the PC on the home network, then pairs with the one-time code it shows. The first PC paired is the main one;
     *  others are backups, in the order they were paired. */
    private void pairPc(Runnable refresh) {
        final PcStore store = new PcStore(prefs);
        final java.util.List<PcPick.Pc> have = store.load();
        LinearLayout box = vbox(dp(20), dp(8));
        TextView how = label("On the PC, run \u201cPair a phone.bat\u201d (or \u201cSet up PC voice.bat\u201d the first time). Enter the code it shows.");
        box.addView(how);
        box.addView(label("PC address"));
        EditText host = new EditText(this);
        host.setSingleLine(true); host.setTextColor(C_INK); host.setHint("looking\u2026");
        host.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        box.addView(host);
        LinearLayout foundBox = vbox(0, 0);
        box.addView(foundBox);
        box.addView(label("Code"));
        EditText code = new EditText(this);
        code.setSingleLine(true); code.setTextColor(C_INK); code.setHint("XXXX-XXXX-XXXX"); code.setTypeface(Typeface.MONOSPACE);
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        box.addView(code);
        TextView msg = label("");
        box.addView(msg);
        final java.util.Map<String, String> foundName = new java.util.concurrent.ConcurrentHashMap<>();
        new Thread(() -> {
            java.util.List<PcLink.Found> f = PcLink.discover(1500);
            for (PcLink.Found x : f) if (x.name != null) foundName.put(x.host, x.name);
            main.post(() -> {
                // (a PC not paired yet first: that's the one being added)
                PcLink.Found pick = null;
                for (PcLink.Found x : f) { boolean known = false; for (PcPick.Pc p : have) known |= p.fp.equals(x.fp); if (!known && pick == null) pick = x; }
                if (pick == null && !f.isEmpty()) pick = f.get(0);
                if (pick == null) { if (host.getText().length() == 0) msg.setText("Couldn't find the PC by itself. Type the address \u201cPair a phone\u201d shows."); return; }
                if (host.getText().length() == 0) host.setText(pick.host);
                boolean known = false;
                for (PcPick.Pc p : have) known |= p.fp.equals(pick.fp);
                msg.setText("Found " + pick.name + "." + (known ? " It's paired already: its code pairs it again. To add another PC, start Loudbook's PC voice on that one." : ""));
                if (f.size() > 1) for (PcLink.Found x : f) {
                    Button b = smallButton(x.name + " (" + x.host + ")");
                    b.setOnClickListener(v -> { host.setText(x.host); msg.setText("Enter the code " + x.name + " shows."); });
                    foundBox.addView(b);
                }
            });
        }, "lb-find-pc").start();
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(have.isEmpty() ? "Pair with my PC" : "Pair another PC").setView(box)
            .setPositiveButton("Pair", null).setNegativeButton("Cancel", null).show();
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String h = host.getText().toString().trim(), c = code.getText().toString().trim();
            if (h.isEmpty() || c.replaceAll("[^A-Za-z0-9]", "").length() < 12) { msg.setText("Enter the PC address and the 12-character code."); return; }
            int port = PcLink.PORT;
            if (h.matches(".*:\\d+$") && h.indexOf(':') == h.lastIndexOf(':')) { port = Integer.parseInt(h.substring(h.indexOf(':') + 1)); h = h.substring(0, h.indexOf(':')); }
            final String fh = h; final int fport = port;
            msg.setText("Pairing\u2026");
            v.setEnabled(false);
            new Thread(() -> {
                try {
                    PcLink l = PcLink.pair(fh, fport, c, Build.MANUFACTURER + " " + Build.MODEL);
                    String name = foundName.get(fh);
                    boolean ts = PcPick.tailscale(l.host);
                    store.paired(new PcPick.Pc(l.fp, l.token, name == null ? fh : name, l.host, l.port, ts ? "" : l.host, ts ? l.host : "", name != null));
                    prefs.edit().putBoolean("pcOn", true).apply();
                    java.util.List<PcPick.Pc> now = store.load();
                    final boolean backup = now.size() > 1 && !now.get(0).fp.equals(l.fp);
                    main.post(() -> {
                        try { dlg.dismiss(); } catch (Exception ignored) { }      // (the screen may have gone meanwhile)
                        if (svc != null) svc.pcChanged();
                        onStatus(backup ? "Paired as a backup. It reads when " + now.get(0).label() + " doesn't answer." : "Paired with your PC. It does the reading when it's on and you're home.", false);
                        main.postDelayed(refresh, 3500);
                        refresh.run();
                    });
                } catch (Exception e) {
                    main.post(() -> { msg.setText("Couldn't pair: " + e.getMessage()); v.setEnabled(true); });
                }
            }, "lb-pair").start();
        });
    }

    // ---------------------------------------------------------------- back up and restore
    private static final int PICK_BACKUP = 51, PICK_RESTORE = 52;

    private void pickBackup(boolean restore) {
        if (Backup.busy) return;
        Intent i = new Intent(restore ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(restore ? "*/*" : "application/zip");           // (some places give a zip another type)
        if (!restore) i.putExtra(Intent.EXTRA_TITLE, "Loudbook backup " + new java.text.SimpleDateFormat("yyyy-MM-dd HH.mm", java.util.Locale.US).format(new java.util.Date()) + ".zip");
        Backup.busy = true;                                          // (a waiting update doesn't close Loudbook behind the file picker)
        try { startActivityForResult(i, restore ? PICK_RESTORE : PICK_BACKUP); }
        catch (Exception e) { Backup.busy = false; backupSays("Backup", "This phone has no app to choose a file with."); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK_BACKUP && code != PICK_RESTORE) return;
        Uri u = result == RESULT_OK && data != null ? data.getData() : null;
        if (u == null) { Backup.busy = false; return; }
        Backup.busy = true;
        if (code == PICK_BACKUP) saveBackup(u); else checkBackup(u);
    }

    private void saveBackup(Uri to) {
        if (svc != null) svc.saveProgress();
        final android.content.Context app = getApplicationContext();
        final AlertDialog d = backupWorking("Backing up");
        new Thread(() -> {
            String title, say;
            try {
                BackupFile.Info i = Backup.save(app, to, line -> main.post(() -> d.setMessage(line + "\n\nKeep Loudbook open.")));
                title = "Backup saved"; say = "Saved, then read back and checked: " + Backup.about(i) + "." + Backup.warning(i);
            } catch (Throwable e) {
                Log.w(TAG, "backup", e);
                try { android.provider.DocumentsContract.deleteDocument(app.getContentResolver(), to); } catch (Exception ignored) { }
                title = Backup.cancel ? "Backup stopped" : "The backup didn't work";
                say = (Backup.cancel ? "No backup was saved." : "Don't count on this file: " + e.getMessage() + ".") + " Everything on the phone is as it was.";
            }
            final String t = title, s = say;
            main.post(() -> { backupDone(d); backupSays(t, s); });
        }, "lb-backup").start();
    }

    private void checkBackup(Uri from) {
        final android.content.Context app = getApplicationContext();
        final AlertDialog d = backupWorking("Checking the backup");
        new Thread(() -> {
            try {
                BackupFile.Info i = Backup.check(app, from, line -> main.post(() -> d.setMessage(line)));
                main.post(() -> {
                    backupDone(d);
                    if (isFinishing() || isDestroyed()) return;
                    Backup.busy = true;
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                        .setTitle("Restore this backup?")
                        .setMessage("Made " + android.text.format.DateFormat.format("MMM d, yyyy, HH:mm", i.made) + ": " + Backup.about(i) + ".\n\n"
                            + "Where the backup and this phone both have a place or setting, the backup's is used. Anything only on this phone stays. You can undo this in Settings. Loudbook will reopen.")
                        .setPositiveButton("Restore", (x, w) -> restoreBackup(from, i))
                        .setNegativeButton("Cancel", (x, w) -> Backup.busy = false)
                        .setOnCancelListener(x -> Backup.busy = false).show();
                });
            } catch (Throwable e) {
                Log.w(TAG, "backup: check", e);
                final boolean stopped = Backup.cancel;
                main.post(() -> { backupDone(d); if (!stopped) backupSays("Can't use this file", "Nothing was changed: " + e.getMessage() + "."); });
            }
        }, "lb-backup").start();
    }

    private void restoreBackup(Uri from, BackupFile.Info i) {
        quietForRestore();
        final android.content.Context app = getApplicationContext();
        final AlertDialog d = backupWorking("Restoring");
        new Thread(() -> {
            try {
                Backup.restore(app, from, i, line -> main.post(() -> d.setMessage(line + "\n\nKeep Loudbook open.")));
                reopen("Restored: " + Backup.about(i) + ".");
            } catch (Throwable e) {
                Log.w(TAG, "backup: restore", e);
                final boolean stopped = Backup.cancel;
                main.post(() -> { backupDone(d); backupSays(stopped ? "Restore stopped" : "The restore didn't work",
                    (stopped ? "" : "It stopped: " + e.getMessage() + ". ") + "Your places and settings are as they were. Books already copied in stay, and you can try again."); });
            }
        }, "lb-backup").start();
    }

    /** Nothing reads or makes chapters meanwhile: they'd save places and files over the restored ones. */
    private void quietForRestore() {
        Backup.busy = true;
        if (svc != null) { svc.pause(); svc.saveProgress(); svc.ahead.cancel(); }
        BookPlayer.pauseIfPlaying();
    }

    /** Starts Loudbook afresh, so nothing held in memory is saved over what was restored; the new start shows the note. */
    private void reopen(String note) {
        android.content.Context app = getApplicationContext();
        app.getSharedPreferences("lb-backup", MODE_PRIVATE).edit().putString("note", note).commit();
        app.startActivity(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        Runtime.getRuntime().exit(0);
    }
    private void showBackupNote() {
        SharedPreferences p = getSharedPreferences("lb-backup", MODE_PRIVATE);
        String n = p.getString("note", "");
        if (n.isEmpty()) return;
        p.edit().remove("note").apply();
        backupSays("Backup", n);
    }

    private AlertDialog backupWorking(String title) {
        Backup.cancel = false;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        AlertDialog d = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title).setMessage("Starting\u2026").setCancelable(false)
            .setNegativeButton("Stop", (x, w) -> Backup.cancel = true).create();
        d.show();
        return d;
    }
    private void backupDone(AlertDialog d) {
        Backup.busy = false;
        if (!prefs.getBoolean("readingMode", false)) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        try { d.dismiss(); } catch (Exception ignored) { }           // (the screen it was on is gone)
    }
    private void backupSays(String title, String text) {
        Log.i("LoudbookTest", "backup: " + title);                   // (backup-test; never what's in it)
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle(title).setMessage(text).setPositiveButton("OK", null).show();
    }

    // ---------------------------------------------------------------- voice commands setup
    private Runnable afterMicPermission, onMicDenied;
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 42) {
            Runnable r = afterMicPermission; afterMicPermission = null;
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) { if (r != null) r.run(); }
            else {
                prefs.edit().putBoolean("voiceCmds", false).apply(); onStatus("Voice commands need the microphone.", true);
                Runnable d = onMicDenied; onMicDenied = null; if (d != null) d.run();     // (the open Settings switch goes off too)
            }
        }
    }

    /** Microphone permission, then the models (about 40 MB, once), then your voice. */
    private void setUpCommands(boolean reteach, Runnable refresh) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            afterMicPermission = () -> setUpCommands(reteach, refresh);
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 42);
            return;
        }
        if (!VoiceCommands.downloaded(this) || !prefs.getBoolean("cmdChecked", false)) {
            prefs.edit().putBoolean("cmdChecked", true).apply();
            onStatus("Getting voice commands ready (about 55 MB, once)…", false);
            new Thread(() -> {
                try {
                    VoiceCommands.fetch(getApplicationContext(), (d, t) -> main.post(() ->
                        onStatus("Getting voice commands ready: " + (100 * d / Math.max(1, t)) + "%", false)));
                    main.post(() -> { onStatus("", false); setUpCommands(reteach, refresh); });
                } catch (Exception e) {
                    main.post(() -> onStatus("Couldn't download voice commands: " + e.getMessage(), true));
                }
            }, "lb-cmd-download").start();
            return;
        }
        if (reteach || VoiceCommands.profile(this) == null) teachVoice(refresh);
        else { if (svc != null) svc.updateListening(); if (refresh != null) refresh.run(); }
    }

    /** Records each command word twice to learn what your voice sounds like. */
    private void teachVoice(Runnable refresh) {
        if (svc == null) return;
        if (svc.isPlaying() && !svc.isPaused()) svc.pause();
        svc.holdListening(true);
        LinearLayout box = vbox(dp(20), dp(12));
        TextView big = text(30, C_AMBER, true);
        big.setGravity(Gravity.CENTER);
        TextView small = text(14, C_DIM, false);
        small.setGravity(Gravity.CENTER);
        small.setText("Say each word when it appears, in your normal voice.");
        box.addView(big); box.addView(small);
        final boolean[] cancelled = {false};
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Set up my voice").setView(box)
            .setNegativeButton("Cancel", (d, w) -> cancelled[0] = true).setCancelable(false).show();
        new Thread(() -> {
            String done;
            try {
                svc.commands.load(getApplicationContext());
                Thread.sleep(600);
                java.util.List<float[]> embs = new java.util.ArrayList<>();
                int spotted = 0, asked = 0;
                for (int round = 0; round < 2 && !cancelled[0]; round++) {
                    for (String w : VoiceCommands.WORDS) {
                        if (cancelled[0]) break;
                        float[] part = null;
                        for (int tries = 0; tries < 3 && part == null && !cancelled[0]; tries++) {
                            final String say = "Loudbook, " + w;
                            final int t = tries;
                            main.post(() -> { big.setText("\u201c" + say + "\u201d"); small.setText(t == 0 ? "Say it now" : "Didn't catch that. Once more."); });
                            Thread.sleep(250);
                            float[] rec = VoiceCommands.record(2.6);
                            part = VoiceCommands.speechPart(rec);
                            if (part != null) {
                                asked++;
                                if (w.equals(svc.commands.spot(rec))) spotted++;
                                embs.add(svc.commands.embed(part));
                            }
                        }
                        main.post(() -> big.setText(""));
                        Thread.sleep(350);
                    }
                }
                if (cancelled[0]) done = null;
                else if (embs.size() < 6) done = "Couldn't hear you clearly enough. Try again somewhere quieter, closer to the phone.";
                else {
                    float[] thr = new float[1];
                    float[] prof = VoiceCommands.buildProfile(embs, thr);
                    VoiceCommands.saveProfile(getApplicationContext(), prof, thr[0]);
                    done = "Done. Loudbook knows your voice. It recognised " + spotted + " of " + asked + " words"
                        + (spotted < asked * 2 / 3 ? ", so speak clearly and not too fast when giving commands." : ".");
                }
            } catch (Throwable t) {
                Log.e(TAG, "voice setup", t);
                done = "Voice setup failed: " + t.getMessage();
            }
            final String msg = done;
            Log.i("LoudbookTest", "voice setup finished: " + msg);
            main.post(() -> {
                try { dlg.dismiss(); } catch (Exception ignored) { }
                if (svc != null) svc.holdListening(false);
                if (msg != null) onStatus(msg, msg.startsWith("Voice setup failed") || msg.startsWith("Couldn't"));
                if (refresh != null) refresh.run();
            });
        }, "lb-voice-setup").start();
    }

    // ---------------------------------------------------------------- fixing how a word is said
    private void fixAWord() {
        Chapter ch = svc != null ? svc.chapter() : null;
        if (ch == null || svc.pos() >= ch.size()) return;
        String sentence = ch.chunks.get(svc.pos()).text;
        java.util.LinkedHashSet<String> words = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("[\\p{L}][\\p{L}'\u2019\\-]*[\\p{L}]|[\\p{L}]").matcher(sentence);
        while (m.find()) if (m.group().length() > 1) words.add(m.group());
        if (words.isEmpty()) return;
        String[] list = words.toArray(new String[0]);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Which word is said wrong?")
            .setItems(list, (d, i) -> fixWord(list[i]))
            .setNegativeButton("Cancel", null).show();
    }

    private void fixWord(String word) {
        LinearLayout box = vbox(dp(20), dp(8));
        TextView how = text(14, C_INK, false);
        how.setText("Spell \u201c" + word + "\u201d the way it should sound, e.g. Tah-vee, Ee-ma, Zan-THOOS. Try it, then save. It applies everywhere.");
        EditText say = new EditText(this);
        say.setSingleLine(true);
        // what it's set to already, if anything
        for (String line : prefs.getString("fixes", "").split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0 && line.substring(0, eq).trim().equalsIgnoreCase(word)) say.setText(line.substring(eq + 1).trim());
        }
        say.setHint("How it sounds");
        box.addView(how); box.addView(say);
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(word).setView(box)
            .setPositiveButton("Save", null).setNeutralButton("Try it", null).setNegativeButton("Cancel", null).show();
        dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            String to = say.getText().toString().trim();
            if (to.isEmpty() || svc == null) return;
            if (svc.isPlaying() && !svc.isPaused()) svc.pause();
            svc.sampleRaw(to);
        });
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String to = say.getText().toString().trim();
            StringBuilder out = new StringBuilder();
            for (String line : prefs.getString("fixes", "").split("\n")) {
                int eq = line.indexOf('=');
                if (line.trim().isEmpty() || (eq > 0 && line.substring(0, eq).trim().equalsIgnoreCase(word))) continue;
                out.append(line).append('\n');
            }
            if (!to.isEmpty()) out.append(word).append(" = ").append(to).append('\n');
            prefs.edit().putString("fixes", out.toString().trim()).apply();
            dlg.dismiss();
            if (svc != null) svc.refreshSay();
            onStatus(to.isEmpty() ? "\u201c" + word + "\u201d is back to how the voice says it." : "Saved: \u201c" + word + "\u201d is said \u201c" + to + "\u201d.", false);
        });
    }

    // ---------------------------------------------------------------- recording a voice for the PC
    static final String VOICE_PASSAGE =
        "The house at the end of the lane had a green door and a garden full of tall grass. Every summer, the children "
        + "who lived there would build a fort under the apple tree and stay out until the light was gone. "
        + "One evening, their grandmother came out with a lantern and a basket of bread. \u201cYou'll miss supper,\u201d she said, "
        + "but she sat down with them anyway, and told them a story about a fox who wanted to see the sea. "
        + "By the time she finished, the stars were out, and nobody wanted to go inside.";

    /** Someone reads a passage into the phone; the PC keeps it and reads books in that voice. */
    private void recordVoice(Runnable done) {
        PcLink l = svc != null ? svc.voice().mainLink() : null;           // (recorded voices are kept on the main PC)
        if (l == null) { onStatus("Pair with your PC and turn \u201cRead with my PC\u201d on first.", true); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 43);
            onStatus("Allow the microphone, then tap \u201cRecord a voice\u201d again.", false);
            return;
        }
        LinearLayout box = vbox(dp(20), dp(8));
        TextView how = text(14, C_INK, false);
        how.setText("Only record someone who's happy for their voice to be used this way.\n\n"
            + "Have them hold the phone near their mouth in a quiet room and read this aloud in their normal reading voice (about 30 seconds):");
        TextView passage = text(16, C_INK, false);
        passage.setText(VOICE_PASSAGE);
        passage.setPadding(0, dp(10), 0, dp(10));
        EditText name = new EditText(this);
        name.setHint("Whose voice is it? (a name)");
        name.setSingleLine(true);
        TextView state = text(13, C_DIM, false);
        box.addView(how); box.addView(passage); box.addView(name); box.addView(state);
        ScrollView sv = new ScrollView(this); sv.addView(box);
        final boolean[] recording = {false};
        final java.io.ByteArrayOutputStream pcm = new java.io.ByteArrayOutputStream();
        final int rate = 24000;
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Record a voice").setView(sv)
            .setPositiveButton("Start recording", null)
            .setNegativeButton("Cancel", (d, w) -> recording[0] = false)
            .setCancelable(false).show();
        Button go = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        go.setOnClickListener(v -> {
            if (!recording[0] && pcm.size() == 0) {
                // start
                recording[0] = true;
                go.setText("Stop");
                state.setText("Recording\u2026 read the passage now.");
                if (svc != null) svc.holdListening(true);
                new Thread(() -> {
                    android.media.AudioRecord r = null;
                    try {
                        int min = android.media.AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT);
                        r = new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC, rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                            android.media.AudioFormat.ENCODING_PCM_16BIT, Math.max(min, rate));
                        r.startRecording();
                        byte[] buf = new byte[rate / 5];
                        long t0 = System.currentTimeMillis();
                        while (recording[0] && System.currentTimeMillis() - t0 < 60_000) {
                            int n = r.read(buf, 0, buf.length);
                            if (n > 0) pcm.write(buf, 0, n);
                            final long secs = (System.currentTimeMillis() - t0) / 1000;
                            main.post(() -> { if (recording[0]) state.setText("Recording\u2026 " + secs + " s" + (secs >= 15 ? " (tap Stop when they've finished)" : "")); });
                        }
                    } catch (Exception e) {
                        main.post(() -> state.setText("The microphone didn't work: " + e.getMessage()));
                    } finally {
                        if (r != null) { try { r.stop(); } catch (Exception ignored) { } r.release(); }
                        recording[0] = false;
                        main.post(() -> { go.setText("Use this recording"); state.setText("Done. Use this recording, or Cancel and try again."); if (svc != null) svc.holdListening(false); });
                    }
                }, "lb-record-voice").start();
                return;
            }
            if (recording[0]) { recording[0] = false; return; }
            // use it
            byte[] wav = VoiceRecording.toWav(pcm.toByteArray(), rate);
            if (wav == null) { state.setText("That's too short or too quiet. Cancel and try again, reading the whole passage."); return; }
            String who = name.getText().toString().trim();
            if (who.isEmpty()) { state.setText("Add a name for this voice first."); return; }
            go.setEnabled(false);
            state.setText("Sending it to your PC\u2026");
            new Thread(() -> {
                try {
                    String id = l.addVoice(who, wav);
                    prefs.edit().putString("pcVoice", id).apply();
                    main.post(() -> {
                        try { dlg.dismiss(); } catch (Exception ignored) { }
                        onStatus("Loudbook now reads in " + who + "'s voice on your PC. Playing a sample\u2026", false);
                        if (svc != null) { svc.restyle(); svc.preview(); }
                        done.run();
                    });
                } catch (Exception e) {
                    main.post(() -> { go.setEnabled(true); state.setText("Your PC couldn't take it: " + e.getMessage()); });
                }
            }, "lb-send-voice").start();
        });
    }

    // ---------------------------------------------------------------- settings
    private Runnable settingsSave;
    /** The voices in a list: a tap chooses one and says a line in it; chapters made ahead with each are counted (they
     *  play straight away only in that voice). */
    private void pickVoice(Spinner voices) {
        // (counting the chapters made ahead reads every one's file: off the main thread)
        new Thread(() -> {
            java.util.Map<Integer, Integer> made = Books.madeByVoice(getApplicationContext());
            main.post(() -> { if (!isFinishing() && !isDestroyed()) showVoicePicker(voices, made); });
        }, "lb-voices").start();
    }
    private void showVoicePicker(Spinner voices, java.util.Map<Integer, Integer> made) {
        String[] names = new String[Voice.VOICES.length];
        int sel = voices.getSelectedItemPosition();
        for (int i = 0; i < names.length; i++) {
            Integer n = made.get(Integer.parseInt(Voice.VOICES[i][0]));
            names[i] = Voice.VOICES[i][1] + (n != null && n > 0 ? "  \u00b7 " + n + (n == 1 ? " chapter" : " chapters") + " made" : "");
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tap a voice to hear it")
            .setSingleChoiceItems(names, sel, (d, i) -> {
                voices.setSelection(i);
                if (svc != null) { svc.setVoice(Integer.parseInt(Voice.VOICES[i][0])); svc.preview(); }
            })
            .setPositiveButton("Use this voice", null)
            // (Cancel: back to the voice it had before the dialog)
            .setNegativeButton("Cancel", (d, w) -> {
                if (sel < 0 || sel >= Voice.VOICES.length || voices.getSelectedItemPosition() == sel) return;
                voices.setSelection(sel);
                if (svc != null) svc.setVoice(Integer.parseInt(Voice.VOICES[sel][0]));
            })
            .show();
    }

    /** (CI screenshots) Settings once the reading service is bound, trying a few times. */
    private void settingsWhenReady(int tries) {
        main.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (svc == null && tries > 0) settingsWhenReady(tries - 1); else showSettings();
        }, 1500);
    }

    private void showSettings() {
        // (opened before the reading service is there: its voice and pause showed the defaults, and Done wrote them over his)
        if (svc == null) { onStatus("Loudbook is still starting: open Settings again in a moment.", false); return; }
        LinearLayout box = vbox(dp(20), dp(8));
        box.addView(header("Voice"));
        Spinner voices = new Spinner(this);
        String[] names = new String[Voice.VOICES.length];
        int sel = 0;
        for (int i = 0; i < names.length; i++) { names[i] = Voice.VOICES[i][1]; if (svc != null && Integer.parseInt(Voice.VOICES[i][0]) == svc.voiceId()) sel = i; }
        voices.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, names));
        voices.setSelection(sel);
        box.addView(voices);
        Button hear = smallButton("Hear this voice");
        hear.setOnClickListener(v -> { if (svc != null) { svc.setVoice(Integer.parseInt(Voice.VOICES[voices.getSelectedItemPosition()][0])); svc.preview(); } });
        box.addView(hear);
        // (every voice in one list: tap one to hear it, with how many chapters were made ahead with it on this phone)
        Button pick = smallButton("Listen and pick a voice");
        pick.setOnClickListener(v -> pickVoice(voices));
        box.addView(pick);
        // what characters say ("in quotes") in a second voice, like a two-person audiobook
        Spinner dlg = new Spinner(this);
        String[] dnames = new String[Voice.VOICES.length];
        int dsel = 0, dcur = svc != null ? svc.dialogueVoice(svc.voiceId()) : 16;
        for (int i = 0; i < dnames.length; i++) { dnames[i] = "Characters: " + Voice.VOICES[i][1]; if (Integer.parseInt(Voice.VOICES[i][0]) == dcur) dsel = i; }
        dlg.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, dnames));
        dlg.setSelection(dsel);
        dlg.setVisibility(prefs.getBoolean("dualVoice", false) ? View.VISIBLE : View.GONE);
        dlg.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) {
                int want = Integer.parseInt(Voice.VOICES[i][0]);
                if (svc == null || want == svc.dialogueVoice(svc.voiceId())) return;     // (the first call, when it's set up)
                prefs.edit().putInt("dialogueVoice", want).apply();
                if (svc != null) svc.restyle();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        box.addView(toggle("Read what characters say in a second voice", prefs.getBoolean("dualVoice", false), (b, on) -> {
            prefs.edit().putBoolean("dualVoice", on).apply();
            dlg.setVisibility(on ? View.VISIBLE : View.GONE);
            if (svc != null) svc.restyle();
        }));
        box.addView(dlg);

        TextView speedLabel = label("Speed " + fmtSpeed(svc != null ? svc.speed() : 1f));
        box.addView(speedLabel);
        SeekBar speed = new SeekBar(this);
        speed.setMax(36);                                         // 0.7 .. 2.5 in 0.05 steps
        speed.setProgress(Math.round(((svc != null ? svc.speed() : 1f) - 0.7f) / 0.05f));
        speed.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar b, int p, boolean user) {
                float s = 0.7f + p * 0.05f; speedLabel.setText("Speed " + fmtSpeed(s));
                if (user && svc != null) { svc.setSpeed(s); speedBtn.setText(fmtSpeed(s)); }
            }
            @Override public void onStartTrackingTouch(SeekBar b) { }
            @Override public void onStopTrackingTouch(SeekBar b) { }
        });
        box.addView(speed);

        box.addView(label("Pause between sentences"));
        Spinner gaps = new Spinner(this);
        String[] gl = {"Short", "Normal", "Long", "Very long"};
        float[] gv = {0.5f, 1f, 1.5f, 2f};
        gaps.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, gl));
        int gsel = 1;
        for (int i = 0; i < gv.length; i++) if (svc != null && Math.abs(svc.pauseScale - gv[i]) < 0.01f) gsel = i;
        gaps.setSelection(gsel);
        gaps.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) { if (svc != null) svc.setPauseScale(gv[i]); }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        box.addView(gaps);

        Switch auto = toggle("Roll into the next chapter", svc == null || svc.autoNext, (b, on) -> { if (svc != null) svc.setAutoNext(on); });
        box.addView(auto);
        // (a phone too slow for the voice: the next chapters are made ahead and kept, so they play straight away)
        box.addView(toggle("Make audio ahead: the next 3 chapters are made while you listen and kept, so a slow phone keeps up"
                + " (whole books: Audiobooks \u203a Make audio now)", prefs.getBoolean("aheadOn", false),
            (b, on) -> { prefs.edit().putBoolean("aheadOn", on).apply(); if (svc != null) { if (on) svc.aheadAfter(svc.chapter()); else svc.ahead.cancel(); } }));
        box.addView(toggle("Tell me when a story I've caught up on has a new chapter", prefs.getBoolean("newChapterAlerts", true),
            (b, on) -> prefs.edit().putBoolean("newChapterAlerts", on).apply()));

        box.addView(label("Sleep timer"));
        Spinner sleep = new Spinner(this);
        // (a minutes timer running shows as its own line, so "Off" then Done turns it off: it showed "Off" and couldn't be)
        long left = svc != null && svc.sleepAt() > 0 ? svc.sleepAt() - System.currentTimeMillis() : 0;
        String[] sl = left > 0
            ? new String[]{"Off", "End of this chapter", "15 minutes", "30 minutes", "45 minutes", "1 hour", "On: " + Math.max(1, (left + 59_999) / 60_000) + " min left"}
            : new String[]{"Off", "End of this chapter", "15 minutes", "30 minutes", "45 minutes", "1 hour"};
        int[] mins = {0, 0, 15, 30, 45, 60, 0};
        sleep.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, sl));
        final int sleepWas = svc != null && svc.stopAtChapterEnd ? 1 : left > 0 ? 6 : 0;
        sleep.setSelection(sleepWas);
        box.addView(sleep);

        box.addView(label("Pronunciation fixes — one per line, e.g.  Tavi = Tah-vee"));
        EditText fixes = new EditText(this);
        fixes.setText(prefs.getString("fixes", ""));
        fixes.setMinLines(3);
        fixes.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        fixes.setTextColor(C_INK); fixes.setTextSize(14); fixes.setTypeface(Typeface.MONOSPACE);
        box.addView(fixes);
        Switch tidy = toggle("Tidy up web-fiction quirks (“Noooo”, “!!!!”, 120/150)", prefs.getBoolean("tidy", true), null);
        box.addView(tidy);

        TextView info = label("");
        if (svc != null) {
            double rt = svc.realtime();
            info.setText("Kokoro on this phone: " + svc.threads() + " processor threads" + (rt > 0 ? String.format(java.util.Locale.US, ", making speech %.1f× faster than it's spoken", rt) : "") + ".");
        }
        box.addView(info);

        box.addView(header("Kindle"));
        TextView kInfo = label("");
        box.addView(kInfo);
        Button kOn = smallButton("Turn on Kindle reading");
        box.addView(kOn);
        box.addView(toggle("Dim the screen while reading Kindle (it has to stay on to turn pages)",
            prefs.getBoolean("kindleDim", true), (b, on) -> prefs.edit().putBoolean("kindleDim", on).apply()));
        Button kDump = smallButton("Show what Loudbook sees in Kindle (to send if something's off)");
        box.addView(kDump);
        Runnable showK = () -> {
            boolean on = KindleService.enabled(this);
            kInfo.setText(on ? "On. Open a book in the Kindle app and tap the round Loudbook button that appears. Loudbook reads with your voice settings and turns the pages; the button pauses and resumes. Hold the button down to copy what Loudbook sees (to paste to Claude if it reads the wrong things). The button only shows while Loudbook is open: swipe Loudbook away in recent apps and it's gone from Kindle. "
                + "It works with books whose publishers let screen readers read them (most do). Gemini isn't used for Kindle, to save its requests."
                : "Loudbook can read the Kindle app aloud the way a screen reader does: it reads the page text Kindle shares with screen readers and turns the pages. "
                + "To turn it on: tap the button below, find Loudbook in the list, and switch it on. If Android says it's a restricted setting: go to Settings \u203a Apps \u203a Loudbook, tap \u22ee (top right), \u201cAllow restricted settings\u201d, then try again.");
            kOn.setVisibility(on ? View.GONE : View.VISIBLE);
            kDump.setVisibility(on ? View.VISIBLE : View.GONE);
        };
        showK.run();
        kOn.setOnClickListener(v -> {
            try { startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
            catch (Exception e) { onStatus("Open Settings \u203a Accessibility \u203a Loudbook.", true); }
        });
        kDump.setOnClickListener(v -> {
            KindleService k = KindleService.me;
            String last = KindleService.lastReport(this);
            if (last != null) {
                // from the last time Kindle was read (or the round button was held down)
                TextView t = text(11, C_INK, false);
                t.setText(last); t.setTextIsSelectable(true); t.setTypeface(Typeface.MONOSPACE); t.setPadding(dp(12), dp(8), dp(12), dp(8));
                ScrollView sv = new ScrollView(this); sv.addView(t);
                new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("What Loudbook saw in Kindle last time").setView(sv)
                    .setPositiveButton("Copy", (dd, w) -> ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                        .setPrimaryClip(android.content.ClipData.newPlainText("Loudbook Kindle", last)))
                    .setNegativeButton("Close", null).show();
                return;
            }
            if (k == null) { kInfo.setText("Kindle reading isn't running. Turn it on first."); return; }
            onStatus("Open a book in Kindle; Loudbook will look in 5 seconds\u2026", false);
            new Thread(() -> {
                try { Thread.sleep(5000); } catch (InterruptedException ignored) { }
                String d = k.dump();
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;            // (a dialog on a closed screen crashed the app)
                    TextView t = text(11, C_INK, false);
                    t.setText(d); t.setTextIsSelectable(true); t.setTypeface(Typeface.MONOSPACE); t.setPadding(dp(12), dp(8), dp(12), dp(8));
                    ScrollView sv = new ScrollView(this); sv.addView(t);
                    new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("What Loudbook sees in Kindle").setView(sv)
                        .setPositiveButton("Copy", (dd, w) -> ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                            .setPrimaryClip(android.content.ClipData.newPlainText("Loudbook Kindle", d)))
                        .setNegativeButton("Close", null).show();
                });
            }, "lb-kindle-dump").start();
        });

        box.addView(header("Best voice: Google Gemini (online)"));
        TextView gInfo = label("");
        box.addView(gInfo);
        Switch gOn = toggle("Read with Gemini", prefs.getBoolean("cloudOn", false), null);
        box.addView(gOn);
        EditText gKey = new EditText(this);
        gKey.setSingleLine(true); gKey.setTextColor(C_INK); gKey.setHint("Paste your Gemini API key");
        gKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        gKey.setText(prefs.getString("cloudKey", ""));
        box.addView(gKey);
        Spinner gVoice = new Spinner(this);
        String[] gvn = new String[CloudVoice.VOICES.length];
        int gsel2 = 0;
        for (int i = 0; i < gvn.length; i++) { gvn[i] = CloudVoice.VOICES[i][0] + " \u2014 " + CloudVoice.VOICES[i][1]; if (CloudVoice.VOICES[i][0].equals(prefs.getString("cloudVoice", "Sulafat"))) gsel2 = i; }
        gVoice.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, gvn));
        gVoice.setSelection(gsel2);
        box.addView(gVoice);
        Spinner gModel = new Spinner(this);
        String[] gml = {"Gemini Flash TTS (best)", "Gemini Flash-Lite TTS (cheaper, faster)"};
        gModel.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, gml));
        gModel.setSelection(prefs.getString("cloudModel", "gemini-3.8-flash-tts").contains("lite") ? 1 : 0);
        box.addView(gModel);
        EditText gStyle = new EditText(this);
        gStyle.setTextColor(C_INK); gStyle.setTextSize(13); gStyle.setMinLines(2);
        gStyle.setText(prefs.getString("cloudStyle", CloudVoice.DEFAULT_STYLE));
        box.addView(gStyle);
        Button gHear = smallButton("Save and hear it (uses a request)");
        box.addView(gHear);
        box.addView(toggle("Record ahead, on into the next chapter (no wait at the chapter turn; every request is packed full, so none goes to waste)",
            prefs.getBoolean("gemPrefetch", true), (b, on) -> prefs.edit().putBoolean("gemPrefetch", on).apply()));
        box.addView(toggle("Going back to a part Gemini didn't record: record it too (uses a request; otherwise the regular voice reads it)",
            prefs.getBoolean("gemBackfill", false), (b, on) -> prefs.edit().putBoolean("gemBackfill", on).apply()));
        box.addView(toggle("Exact sentence timing (the phone listens to each recording once to find where every sentence starts)",
            prefs.getBoolean("gemExact", true), (b, on) -> prefs.edit().putBoolean("gemExact", on).apply()));
        box.addView(toggle("While Gemini is getting a chapter ready, the phone's voice reads (off: Gemini's own voice from the start, as soon as its audio arrives)",
            prefs.getBoolean("gemFill", false), (b, on) -> prefs.edit().putBoolean("gemFill", on).apply()));
        Button gTimes = smallButton("Gemini timing (what took how long)");
        box.addView(gTimes);
        gTimes.setOnClickListener(v -> {
            String start = prefs.getString("gemStart", ""), times = prefs.getString("gemTimes", "");
            String steps = svc != null ? svc.trailText() : "";
            if (steps.isEmpty()) steps = prefs.getString("gemTrail", "");
            String d = (start.isEmpty() ? "" : "Last start: " + start + "\n\n")
                + (steps.isEmpty() ? "" : "Since play was pressed, step by step (minutes:seconds):\n" + steps + "\n\n")
                + (times.isEmpty() ? "No Gemini requests yet." : "Requests, newest first:\n" + times)
                + "\n\nGoogle's wait before audio: about " + Math.round(prefs.getFloat("gemLat", 6f)) + " s; whole recordings made at about "
                + Math.round(prefs.getFloat("gemRate", 1.5f) * 10) / 10.0 + "x listening speed; up to " + prefs.getInt("gemCapChars", 24000) + " letters a request"
                + (new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()).equals(prefs.getString("gemNoStream", ""))
                    ? "; not streamed today (a stream was cut off)" : "; streamed") + ".";
            TextView t = text(12, C_INK, false);
            t.setText(d); t.setTextIsSelectable(true); t.setPadding(dp(16), dp(8), dp(16), dp(8));
            ScrollView sv = new ScrollView(this); sv.addView(t);
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Gemini timing").setView(sv)
                .setPositiveButton("Copy", (dd, w) -> ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                    .setPrimaryClip(android.content.ClipData.newPlainText("Loudbook Gemini timing", d)))
                .setNegativeButton("Close", null).show();
        });
        Runnable showG = () -> {
            String err = svc != null ? svc.cloudError : "";
            int used = svc != null ? svc.cloudRequestsToday() : 0;
            long retry = prefs.getLong("gemRetryAt", 0);
            String wait = retry > System.currentTimeMillis() ? " Google's limit was reached; more requests from " + android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date(retry)) + "." : "";
            gInfo.setText("Requests used today: " + used + "." + wait + " Each request is packed as full as Google allows: when a chapter's end leaves room, the next chapter's start goes in too. Recordings are kept, so going back or hearing a chapter again is free. Reading starts as soon as the first sentence arrives.\n"
                + "Google's Gemini voice is one of the best-rated anywhere. It needs a free API key from aistudio.google.com (Get API key). "
                + "The free tier has daily limits, and Google may use what's sent to improve its products; past that, Google charges about $0.81 per hour of listening. "
                + "Whenever Gemini can't be reached or the limit is hit, your PC or the phone reads instead."
                + (prefs.getString("gemHow", "").isEmpty() ? "" : "\nLast recording: " + prefs.getString("gemHow", "") + ".")
                + (err.isEmpty() ? "" : "\nLast problem: " + err));
        };
        showG.run();
        Runnable saveG = () -> {
            String m = gModel.getSelectedItemPosition() == 1 ? "gemini-3.8-flash-lite-tts" : "gemini-3.8-flash-tts";
            String st = gStyle.getText().toString().trim();
            boolean changed = !gKey.getText().toString().trim().equals(prefs.getString("cloudKey", "")) || gOn.isChecked() != prefs.getBoolean("cloudOn", false)
                || !CloudVoice.VOICES[gVoice.getSelectedItemPosition()][0].equals(prefs.getString("cloudVoice", "Sulafat"))
                || !m.equals(prefs.getString("cloudModel", "gemini-3.8-flash-tts")) || !st.equals(prefs.getString("cloudStyle", CloudVoice.DEFAULT_STYLE));
            prefs.edit().putString("cloudKey", gKey.getText().toString().trim()).putBoolean("cloudOn", gOn.isChecked())
                .putString("cloudVoice", CloudVoice.VOICES[gVoice.getSelectedItemPosition()][0]).putString("cloudModel", m)
                .putString("cloudStyle", st.isEmpty() ? CloudVoice.DEFAULT_STYLE : st).apply();
            if (changed && svc != null) svc.cloudChanged();
        };
        gOn.setOnCheckedChangeListener((b, on) -> saveG.run());
        gHear.setOnClickListener(v -> {
            saveG.run();
            if (gKey.getText().toString().trim().isEmpty()) { gInfo.setText("Paste your Gemini API key first."); return; }
            if (!gOn.isChecked()) gOn.setChecked(true);
            if (svc != null) { svc.preview(); main.postDelayed(showG, 6000); }
        });
        settingsSave = saveG;

        box.addView(header("Voice on your PC (saves battery)"));
        TextView pcInfo = label("");
        box.addView(pcInfo);
        Switch pcOn = toggle("Read with my PC when it's on", prefs.getBoolean("pcOn", false), null);
        box.addView(pcOn);
        Spinner pcStyle = new Spinner(this);
        String[] psl = {"PC voice: natural (graphics card)", "PC voice: Kokoro (same as the phone)", "PC voice: best quality (the PC records chapters ahead)"};
        String[] pse = {"natural", "kokoro", "best"};
        pcStyle.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, psl));
        pcStyle.setSelection(Math.max(0, java.util.Arrays.asList(pse).indexOf(prefs.getString("pcEngine", "natural"))));
        pcStyle.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) {
                String e = pse[Math.max(0, Math.min(pse.length - 1, i))];
                if (!e.equals(prefs.getString("pcEngine", "natural"))) { prefs.edit().putString("pcEngine", e).apply(); if (svc != null && svc.isPlaying()) svc.restyle(); }   // (paused stays paused)
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        box.addView(pcStyle);
        // voices recorded on the PC (someone reads a passage; the natural voice copies them)
        Spinner pcVoice = new Spinner(this);
        java.util.List<PcLink.Recorded> recs = new java.util.ArrayList<>();
        Button pcRecord = smallButton("Record a voice (for example, someone in your family)");
        Button pcVoiceDel = smallButton("Remove this recorded voice");
        Runnable[] loadRecs = new Runnable[1];
        boolean[] recsLoaded = {false};      // (the spinner's first selection, before the PC answered, cleared the chosen voice)
        Runnable fillRecs = () -> {
            java.util.List<String> rnames = new java.util.ArrayList<>();
            rnames.add("Read with: the voice chosen above");
            int rsel = 0;
            for (int i = 0; i < recs.size(); i++) {
                rnames.add("Read with: " + recs.get(i).name + " (recorded)");
                if (recs.get(i).id.equals(prefs.getString("pcVoice", ""))) rsel = i + 1;
            }
            pcVoice.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, rnames));
            pcVoice.setSelection(rsel);
            pcVoiceDel.setVisibility(rsel > 0 ? View.VISIBLE : View.GONE);
        };
        loadRecs[0] = () -> {
            PcLink l = svc != null ? svc.voice().mainLink() : null;
            if (l == null) return;
            new Thread(() -> {
                try {
                    java.util.List<PcLink.Recorded> got = l.voices(4000);
                    main.post(() -> { recs.clear(); recs.addAll(got); recsLoaded[0] = true; fillRecs.run(); });
                } catch (Exception e) { Log.i(TAG, "recorded voices: " + e.getMessage()); }
            }, "lb-voices").start();
        };
        fillRecs.run();
        loadRecs[0].run();
        pcVoice.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) {
                String want = i == 0 || i - 1 >= recs.size() ? "" : recs.get(i - 1).id;
                pcVoiceDel.setVisibility(i > 0 ? View.VISIBLE : View.GONE);
                if (!recsLoaded[0]) return;
                if (want.equals(prefs.getString("pcVoice", ""))) return;
                prefs.edit().putString("pcVoice", want).apply();
                if (svc != null) svc.restyle();
            }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        pcRecord.setOnClickListener(v -> recordVoice(() -> loadRecs[0].run()));
        pcVoiceDel.setOnClickListener(v -> {
            int i = pcVoice.getSelectedItemPosition() - 1;
            PcLink l = svc != null ? svc.voice().mainLink() : null;
            if (i < 0 || i >= recs.size() || l == null) return;
            PcLink.Recorded r = recs.get(i);
            new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setMessage("Remove " + r.name + "'s voice from your PC? The recording is deleted.")
                .setPositiveButton("Remove", (d, w) -> new Thread(() -> {
                    try {
                        l.deleteVoice(r.id);
                        if (r.id.equals(prefs.getString("pcVoice", ""))) { prefs.edit().putString("pcVoice", "").apply(); if (svc != null) svc.restyle(); }
                        main.post(loadRecs[0]);
                    } catch (Exception e) { main.post(() -> onStatus("Couldn't remove it: " + e.getMessage(), true)); }
                }).start())
                .setNegativeButton("Keep", null).show();
        });
        box.addView(pcVoice); box.addView(pcRecord); box.addView(pcVoiceDel);
        // audiobooks the PC recorded (a job in its "Loudbook audiobooks" folder): copied here to play with no connection
        Button pcBooks = smallButton("Copy the PC's finished audiobook chapters to this phone");
        TextView pcBooksInfo = label("");
        box.addView(pcBooks); box.addView(pcBooksInfo);
        pcBooks.setOnClickListener(v -> {
            pcBooks.setEnabled(false);
            pcBooksInfo.setText("Asking your PC\u2026");
            new Thread(() -> {
                String r;
                try { r = BookCopy.copyAll(getApplicationContext(), PcReach.reach(getApplicationContext()), line -> main.post(() -> pcBooksInfo.setText(line))); }
                catch (Exception e) { Log.w("Loudbook", "audiobooks", e); r = "Couldn't copy from your PC: " + e.getMessage() + ". Anything copied so far is kept."; }
                final String rr = r;
                main.post(() -> { pcBooksInfo.setText(rr); pcBooks.setEnabled(true); });
            }, "lb-books").start();
        });
        LinearLayout pcRows = vbox(0, 0);                          // (one row of buttons for each PC)
        Button pcPair = smallButton("Pair with my PC");
        Button pcCheck = smallButton("Look for my PCs now");
        box.addView(pcRows); box.addView(pcPair); box.addView(pcCheck);
        final PcStore pcStore = new PcStore(prefs);
        final Runnable[] showAgain = new Runnable[1];
        Runnable showPc = () -> {
            java.util.List<PcPick.Pc> pcs = pcStore.load();
            boolean paired = !prefs.getString("pcToken", "").isEmpty();
            pcOn.setVisibility(paired ? View.VISIBLE : View.GONE);
            pcStyle.setVisibility(paired && prefs.getBoolean("pcOn", false) ? View.VISIBLE : View.GONE);
            pcVoice.setVisibility(paired && prefs.getBoolean("pcOn", false) ? View.VISIBLE : View.GONE);
            pcRecord.setVisibility(paired && prefs.getBoolean("pcOn", false) ? View.VISIBLE : View.GONE);
            pcBooks.setVisibility(paired ? View.VISIBLE : View.GONE);
            if (!(paired && prefs.getBoolean("pcOn", false))) pcVoiceDel.setVisibility(View.GONE);
            pcPair.setText(paired ? "Pair another PC (a backup), or one of these again" : "Pair with my PC");
            pcCheck.setVisibility(paired && prefs.getBoolean("pcOn", false) ? View.VISIBLE : View.GONE);
            pcCheck.setText(pcs.size() > 1 ? "Look for my PCs now" : "Look for my PC now");
            pcRows.removeAllViews();
            for (int i = 0; i < pcs.size(); i++) {
                final PcPick.Pc p = pcs.get(i);
                if (i > 0) {
                    Button first = smallButton("Make " + p.label() + " the main PC");
                    first.setOnClickListener(x -> { pcStore.makeMain(p.fp); if (svc != null) svc.pcChanged(); showAgain[0].run(); main.postDelayed(showAgain[0], 4000); });
                    pcRows.addView(first);
                }
                Button forget = smallButton(pcs.size() > 1 ? "Forget " + p.label() : "Forget my PC");
                forget.setOnClickListener(x -> new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setMessage("Forget " + p.label() + "? To use it again you'd pair it with a new code.")
                    .setPositiveButton("Forget", (d, w) -> {
                        pcStore.remove(p.fp);
                        if (pcStore.load().isEmpty()) { prefs.edit().putBoolean("pcOn", false).apply(); pcOn.setChecked(false); }
                        if (svc != null) svc.pcChanged();
                        showAgain[0].run(); main.postDelayed(showAgain[0], 4000);
                    }).setNegativeButton("Keep", null).show());
                pcRows.addView(forget);
            }
            Voice v = svc != null ? svc.voice() : null;
            PcPick pk = v == null ? null : v.picker();
            PcPick.Pc cur = pk == null || !paired ? null : pk.current();
            boolean mainNow = cur != null && cur.fp.equals(pcs.get(0).fp);
            PcLink.Health hh = cur == null ? null : pk.health(cur);
            String nat = hh == null ? "" : hh.natural.isEmpty() ? " It has no natural voice (needs an NVIDIA graphics card), so it reads with Kokoro."
                : hh.naturalOk ? " Natural voice: " + hh.natural + (hh.naturalSpeed > 0 ? String.format(java.util.Locale.US, ", %.1f\u00d7 faster than reading.", hh.naturalSpeed) : ".")
                : " Its natural voice is too slow on that graphics card, so it reads with Kokoro.";
            if (hh != null && mainNow && "best".equals(prefs.getString("pcEngine", "natural"))) {
                // (best quality: the full Chatterbox model records the next chapters ahead; what isn't ready yet is read live)
                nat = hh.best.isEmpty() ? " It has no natural voice (needs an NVIDIA graphics card), so it reads with Kokoro."
                    : hh.aheadLoading ? " Loading the best-quality voice on the PC…"
                    : hh.aheadTotal == 0 ? " Best quality: the PC records the chapters ahead once reading starts."
                    : String.format(java.util.Locale.US, " Best quality: %d of the next %d sentences recorded%s.",
                        Math.max(0, hh.aheadTotal - hh.aheadWaiting), hh.aheadTotal,
                        hh.bestSpeed > 0 ? String.format(java.util.Locale.US, " (%.1f\u00d7 reading speed)", hh.bestSpeed) : "")
                      + (hh.aheadWaiting > 0 ? " Sentences not recorded yet are read live." : "");
            }
            String err = pk == null || !paired ? "" : pk.error(pcs.get(0));
            String where = cur != null ? "Reading on " + (pcs.size() > 1 ? cur.label() : "your PC") + " now." + nat
                : !err.isEmpty() ? "Can't reach " + (pcs.size() > 1 ? "any of them" : "it") + " right now (" + err + "), so the phone reads." : "";
            String away = prefs.getString("pcAway", "");
            if (pcs.size() > 1) {
                // several PCs: one line each, in the order they're tried
                boolean on = prefs.getBoolean("pcOn", false);
                StringBuilder s = new StringBuilder(on ? (where.isEmpty() ? "" : where + "\n\n") : "Off: the phone reads.\n\n").append("Tried in this order:");
                for (int i = 0; i < pcs.size(); i++) {
                    PcPick.Pc p = pcs.get(i);
                    String e = pk == null ? "" : pk.error(p);
                    s.append("\n").append(i + 1).append(". ").append(p.label()).append(i == 0 ? " (main PC)" : " (backup)");
                    if (on && pk != null) s.append(cur != null && cur.fp.equals(p.fp) ? ": in use" : pk.ok(p) ? ": ready" : e.isEmpty() ? "" : ": not there (" + e + ")");
                    if (p.away.isEmpty()) s.append(". Only at home so far: for away from home, run \u201cUse PC voice away from home.bat\u201d on it once, then tap \u201cLook for my PCs now\u201d at home");
                }
                s.append("\n").append(pcs.size() + 1).append(". This phone's own voice")
                 .append("\n\nAudiobooks, recorded voices and the best-quality voice are only on ").append(pcs.get(0).label()).append(". A backup reads with Kokoro.");
                pcInfo.setText(s);
                return;
            }
            String awayLine = away.isEmpty() ? " Away from home: run \u201cUse PC voice away from home.bat\u201d on your PC and turn on Tailscale on this phone."
                : " Away from home it's reached through Tailscale (" + away + ") while Tailscale is on on this phone.";
            pcInfo.setText(!paired ? "Run \u201cSet up PC voice.bat\u201d on your PC (in the Loudbook-android folder), then pair here with the code it shows (on your home Wi-Fi). To use it away from home too, also run \u201cUse PC voice away from home.bat\u201d."
                : "Paired with " + prefs.getString("pcName", "your PC") + " (" + prefs.getString("pcHost", "") + "). " + (prefs.getBoolean("pcOn", false) ? where : "Off: the phone reads.") + awayLine);
        };
        showAgain[0] = showPc;
        showPc.run();
        pcCheck.setOnClickListener(v -> {
            if (svc == null) return;
            Voice vv = svc.voice();
            pcCheck.setEnabled(false);
            pcInfo.setText("Looking\u2026");
            new Thread(() -> { vv.checkPc(true); main.post(() -> { pcCheck.setEnabled(true); showPc.run(); main.postDelayed(showPc, 6000); }); }, "lb-pc-look").start();
        });
        if (svc != null && svc.voice() != null && "best".equals(prefs.getString("pcEngine", "natural")) && prefs.getBoolean("pcOn", false)) {
            Voice vv = svc.voice();                              // (fresh numbers for how far ahead the PC is)
            new Thread(() -> { vv.checkPc(); main.post(showPc); }, "lb-pc-health").start();
        }
        pcOn.setOnCheckedChangeListener((b, on) -> { prefs.edit().putBoolean("pcOn", on).apply(); if (svc != null) svc.pcChanged(); main.postDelayed(showPc, 3500); showPc.run(); });
        pcPair.setOnClickListener(v -> pairPc(showPc));

        box.addView(header("Voice commands"));
        box.addView(label("Easiest: \u201cHey Google, pause\u201d, \u201cHey Google, resume\u201d, \u201cHey Google, rewind 30 seconds\u201d, \u201cHey Google, next\u201d (next sentence). Works with the screen off, even in a noisy room. Loudbook's own listening below is optional."));
        Switch cmds = toggle("Listen for \u201cLoudbook\u201d + play, pause, back, forward, beginning, end", prefs.getBoolean("voiceCmds", false), null);
        box.addView(cmds);
        TextView cmdInfo = label("");
        box.addView(cmdInfo);
        Button teach = smallButton(VoiceCommands.profile(this) == null ? "Set up my voice" : "Set up my voice again");
        box.addView(teach);
        Spinner strict = new Spinner(this);
        String[] stl = {"Voice match: relaxed", "Voice match: normal", "Voice match: strict"};
        float[] stv = {-0.06f, 0f, 0.08f};
        strict.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, stl));
        float cur = prefs.getFloat("voiceStrict", 0f);
        strict.setSelection(cur < -0.01f ? 0 : cur > 0.01f ? 2 : 1);
        strict.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> p, View v, int i, long id) { prefs.edit().putFloat("voiceStrict", stv[i]).apply(); }
            @Override public void onNothingSelected(android.widget.AdapterView<?> p) { }
        });
        box.addView(strict);
        Runnable showCmdInfo = () -> {
            boolean on = prefs.getBoolean("voiceCmds", false);
            teach.setVisibility(on ? View.VISIBLE : View.GONE);
            strict.setVisibility(on && VoiceCommands.profile(this) != null ? View.VISIBLE : View.GONE);
            String last = svc != null && svc.lastHeard.length() > 0 ? "\nLast heard: " + svc.lastHeard : "";
            cmdInfo.setText(!on ? "Say \u201cLoudbook, pause\u201d (or play, back, forward, beginning, end) while Loudbook is open or reading. Only your voice counts, so the TV, other people and the story itself are ignored. Nothing you say leaves the phone."
                : VoiceCommands.profile(this) == null ? "One more step: set up your voice (say each command twice)."
                : (svc != null && svc.commands.listening() ? "Listening." : "Ready. Listens while Loudbook is open or reading.") + last);
        };
        showCmdInfo.run();
        cmds.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean("voiceCmds", on).apply();
            showCmdInfo.run();
            if (on) setUpCommands(false, showCmdInfo); else if (svc != null) svc.updateListening();
        });
        teach.setOnClickListener(v -> setUpCommands(true, showCmdInfo));
        onMicDenied = () -> { cmds.setChecked(false); showCmdInfo.run(); };

        // one file with his places, stories, settings and the books' text, kept where he chooses (Backup)
        box.addView(header("Backup"));
        box.addView(label("Keeps your place in every story and book, your settings, your books' text and the chapters made on this phone in one file, saved where you choose (Google Drive, for example). "
            + "Not in it: passwords, your PC pairing, your taught voice, and the audiobook recordings themselves (your PC has those). The file shows what you've been reading, so keep it somewhere private."));
        Button backUp = smallButton("Back up"), restoreB = smallButton("Restore from a backup");
        backUp.setOnClickListener(v -> pickBackup(false));
        restoreB.setOnClickListener(v -> pickBackup(true));
        box.addView(backUp); box.addView(restoreB);
        if (Backup.canUndo(this)) {
            Button undoB = smallButton("Undo the last restore");
            undoB.setOnClickListener(v -> new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setMessage("Go back to the places and settings this phone had just before the last restore? Anything you've read since then goes back too. Loudbook will reopen.")
                .setPositiveButton("Undo", (d, w) -> {
                    quietForRestore();
                    new Thread(() -> {
                        try { Backup.undo(getApplicationContext()); reopen("Undone: your places and settings are as they were before the restore."); }
                        catch (Exception e) { Log.w(TAG, "backup: undo", e); Backup.busy = false; main.post(() -> backupSays("Couldn't undo", "Nothing was changed: " + e.getMessage() + ".")); }
                    }, "lb-backup").start();
                })
                .setNegativeButton("Cancel", null).show());
            box.addView(undoB);
        }

        TextView ver = label("Version " + BuildInfo.VERSION + (Updater.enabled() ? "" : " (updates off in this build)"));
        ver.setTag("end");
        box.addView(ver);
        if (Updater.enabled()) {
            Button check = smallButton("Check for updates");
            check.setOnClickListener(v -> {
                ver.setText("Version " + BuildInfo.VERSION + " — checking…");
                Updater.check(getApplicationContext(), true, () -> main.post(() -> {
                    int code = Updater.readyCode(this);
                    String err = Updater.lastError(this);
                    ver.setText("Version " + BuildInfo.VERSION + " — " + (code > 0 ? "update " + Updater.readyName(this) + " downloaded."
                        : err.length() > 0 ? "couldn't check (" + err + ")." : "up to date."));
                    refreshUpdate();
                }));
            });
            box.addView(check);
        }

        foldSections(box);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        AlertDialog settingsDlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Loudbook")
            .setView(sv)
            .setPositiveButton("Done", (d, w) -> {
                if (settingsSave != null) settingsSave.run();
                if (svc != null) {
                    svc.setVoice(Integer.parseInt(Voice.VOICES[voices.getSelectedItemPosition()][0]));
                    int k = sleep.getSelectedItemPosition();
                    // (only when changed here: a 30-minute timer running shows "Off" here, and Done for any other setting
                    //  turned it off)
                    if (k != sleepWas) {
                        svc.setSleep(mins[k], k == 1);
                        if (BookPlayer.isPlaying()) BookPlayer.setSleep(mins[k], k == 1);   // (an audiobook playing now too)
                    }
                }
                String f = fixes.getText().toString();
                boolean changed = !f.equals(prefs.getString("fixes", "")) || tidy.isChecked() != prefs.getBoolean("tidy", true);
                prefs.edit().putString("fixes", f).putBoolean("tidy", tidy.isChecked()).apply();
                if (changed && svc != null) svc.refreshSay();
            })
            .create();
        // (a tap beside the long dialog closed it without Done: a pasted key or a new sleep timer silently lost)
        settingsDlg.setCanceledOnTouchOutside(false);
        settingsDlg.show();
    }

    // ---------------------------------------------------------------- layout (built in code)
    private View buildUi() {
        LinearLayout root = vbox(0, 0);
        root.setBackgroundColor(C_BG);
        root.setFitsSystemWindows(true);

        LinearLayout top = hbox(dp(8), dp(6));
        top.setBackgroundColor(C_PANEL);
        View home = imageButton(R.drawable.ic_home, C_DIM, 0);
        home.setOnClickListener(v -> web.loadUrl(homeUrl()));
        top.addView(home);
        address = new EditText(this);
        address.setSingleLine(true);
        address.setHint("Chapter link or search Royal Road");
        address.setHintTextColor(C_DIM); address.setTextColor(C_INK); address.setTextSize(14);
        address.setImeOptions(EditorInfo.IME_ACTION_GO);
        address.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        address.setBackground(round(C_BG, dp(8), C_LINE));
        address.setPadding(dp(10), dp(6), dp(10), dp(6));
        address.setOnEditorActionListener((v, a, e) -> { go(address.getText().toString()); return true; });
        top.addView(address, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // text only, full screen: no voice, nothing but the page (readingMode)
        TextView readBtn = text(15, C_DIM, true);
        readBtn.setText("Aa");
        readBtn.setContentDescription("Read the page myself, full screen, with no voice");
        readBtn.setPadding(dp(10), dp(6), dp(6), dp(6));
        readBtn.setOnClickListener(v -> setReadingMode(true));
        top.addView(readBtn);
        View menu = imageButton(R.drawable.ic_settings, C_DIM, 0);
        menu.setOnClickListener(v -> showSettings());
        top.addView(menu);
        root.addView(top);
        topBar = top;

        web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        LinearLayout player = vbox(dp(14), dp(10));
        playerPanel = player;
        player.setBackgroundColor(C_PANEL);
        storyText = text(11, C_AMBER, true);
        storyText.setAllCaps(true);
        chapterText = text(16, C_INK, true);
        chapterText.setSingleLine(true); chapterText.setEllipsize(TextUtils.TruncateAt.END);
        nowText = text(15, C_INK, false);
        nowText.setMaxLines(3); nowText.setEllipsize(TextUtils.TruncateAt.END);
        nowText.setTypeface(Typeface.SERIF);
        // tap the sentence being read: fix how a word in it is said
        nowText.setOnClickListener(v -> fixAWord());
        nowText.setPadding(0, dp(4), 0, dp(4));
        statusText = text(12, C_DIM, false);
        updateBtn = smallButton("");
        updateBtn.setVisibility(View.GONE);
        updateBtn.setTextSize(13);
        player.addView(updateBtn);
        // the chapter's title, with "Voice" beside it: which voice made what's being heard (the PC's recording, made ahead,
        // the phone's Kokoro, the PC, Gemini) and how long the chapter took to start
        LinearLayout titleRow = hbox(0, 0);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(chapterText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView voiceBtn = text(12, C_AMBER, true);
        voiceBtn.setText("Voice ⓘ");
        voiceBtn.setContentDescription("Which voice is reading this chapter");
        voiceBtn.setPadding(dp(10), dp(6), 0, dp(6));
        voiceBtn.setClickable(true); voiceBtn.setFocusable(true);
        if (Build.VERSION.SDK_INT >= 26) voiceBtn.setTooltipText(voiceBtn.getContentDescription());
        voiceBtn.setOnClickListener(v -> showVoiceReport());
        titleRow.addView(voiceBtn);
        player.addView(storyText); player.addView(titleRow); player.addView(nowText); player.addView(statusText);

        readThisBtn = smallButton("Read this page instead");
        readThisBtn.setVisibility(View.GONE);
        readThisBtn.setOnClickListener(v -> { if (svc != null && pageChapter != null) svc.setChapter(pageChapter, 0, true); v.setVisibility(View.GONE); });
        player.addView(readThisBtn);

        // while Gemini reads: the highlight can be moved on or back to where the voice really is
        // (the recording is re-cut there, and reading carries on from the same word)
        nudgeRow = hbox(0, 0);
        nudgeRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView nl = text(12, C_DIM, false);
        nl.setText("Highlight out of step with the voice?");
        nudgeRow.addView(nl, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button nBack = smallButton("\u25C0 Back"), nOn = smallButton("On \u25B6");
        nBack.setContentDescription("The voice is a sentence behind the highlight: move the highlight back");
        nOn.setContentDescription("The voice is a sentence ahead of the highlight: move the highlight on");
        for (Button nb : new Button[]{nBack, nOn}) { nb.setTextSize(12); nb.setMinHeight(0); nb.setMinimumHeight(0); nb.setPadding(dp(10), dp(2), dp(10), dp(2)); }
        nBack.setOnClickListener(v -> { if (svc != null) svc.nudge(-1); });
        nOn.setOnClickListener(v -> { if (svc != null) svc.nudge(1); });
        nudgeRow.addView(nBack); nudgeRow.addView(nOn);
        nudgeRow.setVisibility(View.GONE);
        player.addView(nudgeRow);

        LinearLayout ctl = hbox(0, dp(4));
        ctl.setGravity(Gravity.CENTER);
        View prevCh = imageButton(R.drawable.ic_prev_ch, C_INK, 0), back = imageButton(R.drawable.ic_back, C_INK, 0),
            fwd = imageButton(R.drawable.ic_fwd, C_INK, 0), nextCh = imageButton(R.drawable.ic_next_ch, C_INK, 0);
        playBtn = imageButton(R.drawable.ic_play, 0xFF1B1712, C_AMBER);
        LinearLayout.LayoutParams big = new LinearLayout.LayoutParams(dp(64), dp(64));
        big.setMargins(dp(10), 0, dp(10), 0);
        // names for screen readers (and long-press tooltips)
        prevCh.setContentDescription("Previous chapter"); back.setContentDescription("Back a sentence");
        fwd.setContentDescription("Forward a sentence"); nextCh.setContentDescription("Next chapter");
        playBtn.setContentDescription("Play or pause");
        for (View v : new View[]{prevCh, back, fwd, nextCh, playBtn}) if (Build.VERSION.SDK_INT >= 26) v.setTooltipText(v.getContentDescription());
        prevCh.setOnClickListener(v -> chapterStep(false));
        nextCh.setOnClickListener(v -> chapterStep(true));
        back.setOnClickListener(v -> { if (svc != null) svc.step(svc.pos() - 1); });
        fwd.setOnClickListener(v -> { if (svc != null) svc.step(svc.pos() + 1); });
        playBtn.setOnClickListener(v -> play());
        speedBtn = iconButton("1.0×");
        speedBtn.setTextSize(13);
        speedBtn.setOnClickListener(v -> {
            if (svc == null) return;
            float[] steps = {0.8f, 1f, 1.15f, 1.3f, 1.5f, 1.75f, 2f, 2.5f};
            float s = svc.speed(), nx = steps[0];
            for (float st : steps) if (st > s + 0.01f) { nx = st; break; }
            svc.setSpeed(nx); speedBtn.setText(fmtSpeed(nx));
        });
        // the small buttons share the width evenly, so the speed never gets squeezed into a column
        speedBtn.setSingleLine(true);
        speedBtn.setPadding(0, dp(4), 0, dp(4));
        for (View v : new View[]{prevCh, back}) ctl.addView(v, new LinearLayout.LayoutParams(0, dp(48), 1f));
        big.setMargins(dp(6), 0, dp(6), 0);
        ctl.addView(playBtn, big);
        for (View v : new View[]{fwd, nextCh, speedBtn}) ctl.addView(v, new LinearLayout.LayoutParams(0, dp(48), 1f));
        player.addView(ctl);
        root.addView(player);
        renderNow();
        // reading mode's own small controls, over the page: text size and the way out
        android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
        frame.addView(root);
        LinearLayout rc = hbox(dp(4), dp(2));
        rc.setBackground(round(0xCC1E1B17, dp(18), C_LINE));
        for (String[] b : new String[][]{{"A\u2212", "Smaller text"}, {"A+", "Bigger text"}, {"\u2715", "Leave reading mode"}}) {
            TextView t = text(15, C_INK, true);
            t.setText(b[0]); t.setContentDescription(b[1]);
            t.setPadding(dp(12), dp(8), dp(12), dp(8));
            t.setOnClickListener(v -> {
                if (b[0].equals("A+")) zoomText(10);
                else if (b[0].startsWith("A")) zoomText(-10);
                else setReadingMode(false);
            });
            rc.addView(t);
        }
        android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        lp.setMargins(0, dp(10), dp(10), 0);
        rc.setVisibility(View.GONE);
        frame.addView(rc, lp);
        readingControls = rc;
        return frame;
    }

    /** "Voice ⓘ" by the chapter's title: which voice is reading this chapter, from ReaderService.voiceReport. */
    private void showVoiceReport() {
        if (svc == null) return;
        TextView t = text(14, C_INK, false);
        t.setTextIsSelectable(true); t.setPadding(dp(20), dp(8), dp(20), dp(8));
        ScrollView sv = new ScrollView(this); sv.addView(t);
        // (made off the main thread: it may read the chapter's recording details from storage)
        boolean[] busy = {false};
        Runnable fill = () -> {
            ReaderService s = svc;
            if (s == null || busy[0]) return;
            busy[0] = true;
            new Thread(() -> {
                String r;
                try { r = s.voiceReport(); } catch (Exception e) { r = "Couldn't tell: " + e; }
                final String rr = r;
                main.post(() -> { busy[0] = false; if (!rr.contentEquals(t.getText())) t.setText(rr); });
            }, "lb-which-voice").start();
        };
        t.setText("\u2026");
        fill.run();
        AlertDialog dlg = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Which voice?")
            .setView(sv)
            .setPositiveButton("Close", null)
            .setNeutralButton("Copy", (d, w) -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Loudbook voice", t.getText()));
            })
            .create();
        // (kept up to date while it's open: the first sentence may still be on its way)
        Runnable[] tick = new Runnable[1];
        tick[0] = () -> { if (dlg.isShowing()) { fill.run(); main.postDelayed(tick[0], 1000); } };
        dlg.setOnShowListener(d -> main.postDelayed(tick[0], 1000));
        dlg.show();
    }

    // ---------------------------------------------------------------- reading mode: text only, full screen
    private View topBar, readingControls;
    private boolean readingMode;

    /** On: the voice stops, the address bar and player go, the page fills the screen (the bars come back with a swipe),
     *  and the screen stays on. Chapters opened meanwhile aren't read aloud. Back or \u2715 leaves it. */
    void setReadingMode(boolean on) {
        if (!on && readingMode) { leaveReadingMode(); return; }
        if (on) { placedUrl = null; movedByHim = false; }
        applyReadingMode(on);
    }

    /** The chapter whose place reading mode last opened the page at (each chapter once, not on every place saved). */
    private String placedUrl;
    /** Reading mode: he has scrolled the page himself since it was opened at his place (touchAt: his last touch). */
    private boolean movedByHim;
    private long touchAt;

    /** Reading mode: where he has got to on the page (the paragraph at the top of the screen; in one that starts above it,
     *  the sentence cut by the top edge), as a sentence of the chapter, or -1. */
    private void topOfScreen(java.util.function.BiConsumer<Chapter, Integer> done) {
        final Chapter pc = pageChapter;
        String u = web.getUrl();
        if (pc == null || svc == null || "kindle".equals(pc.site) || pc.url.startsWith("text:") || u == null || !pc.url.equals(u)) { done.accept(null, -1); return; }
        web.evaluateJavascript("window.LB && LB.topSpot ? LB.topSpot() : ''", r -> {
            int block, n; String para;
            try { JSONObject o = new JSONObject(new org.json.JSONArray("[" + r + "]").getString(0)); block = o.optInt("i", -1); para = o.optString("text", ""); n = o.optInt("n", 0); }
            catch (Exception e) { done.accept(null, -1); return; }
            if (block < 0 || svc == null) { done.accept(null, -1); return; }
            Chapter playing = svc.chapter();
            Chapter c = playing != null && playing.url.equals(pc.url) ? playing : pc;
            int i = c.firstOfParagraph(para, block);
            if (i < 0) { done.accept(null, -1); return; }
            int b = c.chunks.get(i).block;
            while (i + 1 < c.size() && c.chunks.get(i + 1).block == b && c.offsetInBlock(i + 1) <= n) i++;
            done.accept(c, i);
        });
    }

    /** Reading mode: the place he has scrolled to is where the voice goes on from (saved as he reads). Not while the
     *  voice is reading aloud (a headset button in reading mode): its own place wins then. */
    private void keepPlace(Chapter c, int i) {
        if (c == null || i < 0 || svc == null) return;
        if (svc.isPlaying() && !svc.isPaused()) return;
        Chapter now = svc.chapter();
        if (now == null || !now.url.equals(c.url)) { placedUrl = c.url; svc.setChapter(c, i, false); svc.saveProgress(); return; }
        if (i == svc.pos()) return;
        if (svc.isPlaying()) svc.step(i); else svc.seek(i);
    }
    private final Runnable trackTop = () -> { if (readingMode) topOfScreen(this::keepPlace); };

    /** Back from reading mode: the voice goes on from the sentence he had got to, and it's lit at the top of the screen. */
    private void leaveReadingMode() {
        main.removeCallbacks(trackTop);
        java.util.function.BiConsumer<Chapter, Integer> back = (c, i) -> {
            keepPlace(c, i);
            applyReadingMode(false);
            if (c == null || i < 0 || svc == null) return;
            // (after the page has been laid out again: the bars are back and the text size is the normal one)
            main.postDelayed(() -> {
                Chapter now = svc == null ? null : svc.chapter();
                String u = web.getUrl();
                if (readingMode || now == null || !now.url.equals(c.url) || u == null || !u.equals(c.url)) return;
                int at = svc.pos();
                if (at < 0 || at >= now.size()) return;
                Chapter.Chunk k = now.chunks.get(at);
                if (k.block >= 0) web.evaluateJavascript("window.LB && LB.highlight(" + k.block + "," + JSONObject.quote(k.text) + "," + now.offsetInBlock(at) + "," + at + ",true)", null);
            }, 350);
        };
        // (not scrolled since the page was opened at his place: that place stands)
        Chapter pc = pageChapter, sc = svc == null ? null : svc.chapter();
        if (!movedByHim && pc != null && sc != null && pc.url.equals(placedUrl) && sc.url.equals(pc.url)) back.accept(sc, svc.pos());
        else topOfScreen(back);
    }

    private void applyReadingMode(boolean on) {
        readingMode = on;
        prefs.edit().putBoolean("readingMode", on).apply();
        if (on) {
            BookPlayer.pauseIfPlaying();
            web.evaluateJavascript("window.LB && LB.clear()", null);     // (no sentence lit up on the page)
        }
        if (svc != null) svc.setQuiet(on);
        topBar.setVisibility(on ? View.GONE : View.VISIBLE);
        String u = web.getUrl();
        playerPanel.setVisibility(on || (u != null && u.startsWith(BOOKS)) ? View.GONE : View.VISIBLE);
        readingControls.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                if (on) {
                    c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(android.view.WindowInsets.Type.systemBars());
                } else c.show(android.view.WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(on
                ? View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                : 0);
        }
        web.getSettings().setTextZoom(on ? prefs.getInt("readZoom", 100) : 100);
    }

    private void zoomText(int d) {
        int z = Math.max(60, Math.min(250, prefs.getInt("readZoom", 100) + d));
        prefs.edit().putInt("readZoom", z).apply();
        web.getSettings().setTextZoom(z);
    }

    // small view helpers
    private int dp(float v) { return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics())); }
    private LinearLayout vbox(int padH, int padV) { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL); l.setPadding(padH, padV, padH, padV); return l; }
    private LinearLayout hbox(int padH, int padV) { LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.HORIZONTAL); l.setGravity(Gravity.CENTER_VERTICAL); l.setPadding(padH, padV, padH, padV); return l; }
    private TextView text(float sp, int color, boolean bold) { TextView t = new TextView(this); t.setTextSize(sp); t.setTextColor(color); if (bold) t.setTypeface(Typeface.DEFAULT_BOLD); return t; }
    /**
     * Settings in sections that open and close (tap a title), so it isn't one long scroll. "Voice"
     * starts open; each section remembers whether it was left open. Everything from the version
     * line down stays outside.
     */
    private void foldSections(LinearLayout box) {
        java.util.List<View> kids = new java.util.ArrayList<>();
        for (int i = 0; i < box.getChildCount(); i++) kids.add(box.getChildAt(i));
        box.removeAllViews();
        LinearLayout section = null;
        for (View v : kids) {
            if ("hdr".equals(v.getTag())) {
                TextView h = (TextView) v;
                String name = h.getText().toString();
                LinearLayout sec = new LinearLayout(this);
                sec.setOrientation(LinearLayout.VERTICAL);
                boolean open = prefs.getBoolean("open:" + name, name.equals("Voice"));
                sec.setVisibility(open ? View.VISIBLE : View.GONE);
                h.setText((open ? "\u25BE  " : "\u25B8  ") + name);
                h.setOnClickListener(x -> {
                    boolean now = sec.getVisibility() != View.VISIBLE;
                    sec.setVisibility(now ? View.VISIBLE : View.GONE);
                    h.setText((now ? "\u25BE  " : "\u25B8  ") + name);
                    prefs.edit().putBoolean("open:" + name, now).apply();
                });
                box.addView(h);
                box.addView(sec);
                section = sec;
                continue;
            }
            if ("end".equals(v.getTag())) section = null;
            (section != null ? section : box).addView(v);
        }
    }

    /** A section title in Settings: bigger and brighter, with room above. */
    private TextView header(String s) {
        TextView t = text(17, C_AMBER, true); t.setText(s); t.setPadding(0, dp(22), 0, dp(6));
        t.setTag("hdr");
        return t;
    }
    private TextView label(String s) { TextView t = text(13, C_DIM, false); t.setText(s); t.setPadding(0, dp(12), 0, dp(4)); return t; }
    private TextView iconButton(String s) {
        TextView t = text(20, C_INK, false); t.setText(s); t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(44)); t.setMinHeight(dp(44)); t.setPadding(dp(6), dp(4), dp(6), dp(4));
        t.setClickable(true); t.setFocusable(true);
        return t;
    }
    private android.widget.ImageView imageButton(int res, int tint, int fill) {
        android.widget.ImageView v = new android.widget.ImageView(this);
        v.setImageResource(res);
        v.setColorFilter(tint);
        v.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        v.setMinimumWidth(dp(48)); v.setMinimumHeight(dp(48));
        v.setPadding(dp(10), dp(10), dp(10), dp(10));
        v.setClickable(true); v.setFocusable(true);
        if (fill != 0) v.setBackground(round(fill, dp(32), 0));
        return v;
    }
    private Button smallButton(String s) { Button b = new Button(this); b.setText(s); b.setAllCaps(false); return b; }
    private Switch toggle(String s, boolean on, CompoundButton.OnCheckedChangeListener l) {
        Switch w = new Switch(this); w.setText(s); w.setTextColor(C_INK); w.setChecked(on); w.setPadding(0, dp(10), 0, dp(4));
        if (l != null) w.setOnCheckedChangeListener(l);
        return w;
    }
    private static GradientDrawable round(int fill, int radius, int stroke) {
        GradientDrawable g = new GradientDrawable(); g.setColor(fill); g.setCornerRadius(radius);
        if (stroke != 0) g.setStroke(2, stroke);
        return g;
    }
    private static String fmtSpeed(float s) { String t = String.format(java.util.Locale.US, "%.2f", s).replaceAll("0$", ""); return t + "×"; }
    private void hideKeyboard() { ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(address.getWindowToken(), 0); web.requestFocus(); }
    /** The changes in "What's new" not dismissed yet, one per line, newest first (not on a first install: everything is
     *  new then). Each change is shown once: Got it / ✕ marks them all seen (News). */
    private String newsToShow() {
        String raw = readAsset("web/new.txt"), n = raw.trim();
        if (!prefs.contains("newsSeenItems")) {
            java.util.Set<String> seen;
            if (!prefs.contains("newsSeen") && !prefs.contains("lastUrl")) seen = News.allSeen(n, new java.util.HashSet<>());   // (first install)
            // (from the old way, one hash of the whole file: the updates since then are new)
            else seen = News.seenFromOld(raw, prefs.getInt("newsSeen", 0));
            prefs.edit().putStringSet("newsSeenItems", seen).apply();
        }
        return TextUtils.join("\n", News.unseen(n, prefs.getStringSet("newsSeenItems", new java.util.HashSet<>()), 12));
    }

    private String readAsset(String path) {
        try (InputStream in = getAssets().open(path)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        catch (Exception e) { throw new RuntimeException(e); }
    }
}
