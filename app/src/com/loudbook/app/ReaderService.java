package com.loudbook.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.PlaybackParams;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Plays a chapter, sentence by sentence, in the background: makes each sentence a few sentences
 * ahead (Kokoro on the phone, the PC, or Gemini), plays it, and goes on to the next chapter by
 * itself (loaded ahead in a browser with no screen, see ChapterFetcher). Runs as a foreground
 * service with a media notification, so it keeps going with the screen off and the lock-screen,
 * headset and "Hey Google" controls work.
 */
public class ReaderService extends Service {
    static final String TAG = "Loudbook";
    static final String ACT_PLAY = "lb.play", ACT_PAUSE = "lb.pause", ACT_TOGGLE = "lb.toggle",
        ACT_BACK = "lb.back", ACT_FWD = "lb.fwd", ACT_STOP = "lb.stop";
    static final int NOTIF_ID = 7;
    static final int READ_AHEAD = 8;

    /** What the screen hears about. Always called on the main thread. */
    interface Listener {
        void onState(boolean playing, boolean busy);
        void onSpeaking(Chapter ch, int pos);
        void onStatus(String text, boolean error);
        /** The chapter ended and there's a next one: please open it and call setChapter(..., true). */
        void onNeedChapter(String url);
        void onFinished(Chapter ch);
        /** Gemini: please load this chapter's text (quietly) so it can be recorded ahead of time. */
        default void onPrefetch(String url) { }
        /** The service went on to the next chapter by itself (it loads it ahead). */
        default void onTurned(Chapter from, Chapter to) { }
        /** Reading picked up the last story by itself (play with nothing open: the headphones, "Hey Google"). */
        default void onOpened(Chapter ch) { }
    }

    final class LocalBinder extends Binder { ReaderService service() { return ReaderService.this; } }
    private final IBinder binder = new LocalBinder();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Voice voice = new Voice();
    /** Loads the voice (its own thread: speech-making waits for it on the synth thread). */
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ExecutorService synth = Executors.newSingleThreadExecutor();
    private final Map<Integer, Future<Voice.Clip>> clips = new HashMap<>();
    private Listener listener;
    private SharedPreferences prefs;

    private Chapter chapter;
    private volatile int pos = 0;
    private volatile boolean playing = false;
    private volatile boolean paused = false;
    private volatile int gen = 0;                  // bumped on every stop/seek/chapter change
    private int clipsGen = 0;                      // which chapter+voice the cached clips belong to
    private Thread player;
    private AudioTrack track;
    private long framesWritten = 0;
    /** The madeAt of the last clip queued on the track (stream). */
    private float rateMadeAt = 1f;
    private float speed = 1f;
    private int sid = 3;
    boolean autoNext = true;
    private long sleepAt = 0;                      // epoch ms, 0 = off
    boolean stopAtChapterEnd = false;
    private volatile boolean voiceLoading = false;
    private double audioSecs = 0, workSecs = 0;    // how fast Kokoro runs here

    private MediaSession session;
    private PowerManager.WakeLock wake;
    private AudioManager audio;
    private AudioFocusRequest focus;
    private boolean pausedForFocus = false;
    private boolean foreground = false;

    // ---------------------------------------------------------------- lifecycle
    @Override public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("lb", MODE_PRIVATE);
        try (java.io.InputStream in = getAssets().open(AsrAligner.WARM)) {          // (the recogniser's warm-up speech)
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384]; for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
            asr.warm(o.toByteArray());
        } catch (IOException e) { Log.w(TAG, "recogniser warm-up", e); }
        speed = prefs.getFloat("speed", 1f);
        pauseScale = prefs.getFloat("pauseScale", 1f);
        cloudRetryAt = prefs.getLong("gemRetryAt", 0);
        if (!prefs.getBoolean("gemFix1", false)) {
            // (until 0.2.16x the end of every recording was taken for Google stopping early, which made
            // each request a little smaller and could turn streaming off for the day: start afresh)
            prefs.edit().remove("gemCapChars").remove("gemNoStream").putBoolean("gemFix1", true).apply();
        }
        if (!prefs.getBoolean("gemFix2", false)) {
            // (and still, until 0.2.15x, a recording with its last sentence left out or not made out:
            // the requests had shrunk to the smallest size and weren't streamed. Start afresh again)
            prefs.edit().remove("gemCapChars").remove("gemNoStream").putBoolean("gemFix2", true).apply();
        }
        if (KindleService.testBuild() && !prefs.getString("gemHost", "").isEmpty()) CloudVoice.HOST = prefs.getString("gemHost", "");   // (the emulator test's stand-in Google)
        if (prefs.getBoolean("cloudOn", false)) main.postDelayed(this::asrReady, 3000);   // (so Gemini can stream from the first chapter)
        sid = prefs.getInt("voice", 3);
        autoNext = prefs.getBoolean("autoNext", true);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        wake = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "loudbook:reading");
        wake.setReferenceCounted(false);
        session = new MediaSession(this, "Loudbook");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { play(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { pause(); }
            @Override public void onSkipToNext() { step(pos + 1); }
            @Override public void onSkipToPrevious() { step(pos - 1); }
            @Override public void onFastForward() { step(pos + 1); }
            @Override public void onRewind() { step(pos - 1); }
            // "Hey Google, rewind 30 seconds" / "start over": a time in the chapter, to its sentence
            @Override public void onSeekTo(long ms) { Chapter c = chapter; if (c != null) step(sentenceAt(c, ms)); }
            // "Hey Google, play Loudbook" / "resume"
            @Override public void onPlayFromSearch(String query, android.os.Bundle extras) { play(); }
            @Override public void onPlayFromMediaId(String id, android.os.Bundle extras) { play(); }
        });
        session.setActive(true);
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel("reading", "Reading aloud", NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        voice.attach(this);
        // (another PC took over: the main one, back again, needs the list of sentences to record ahead once more)
        voice.picker().onSwitch = () -> { aheadSent = ""; main.post(this::pcAhead); };
        // (reading mode, text only: the voice isn't loaded until something is read aloud; see setQuiet)
        quiet = prefs.getBoolean("readingMode", false);
        if (!quiet) warmUp();
        // headphones unplugged or Bluetooth dropped: pause instead of carrying on out loud
        android.content.IntentFilter noisy = new android.content.IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisyReceiver, noisy, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(noisyReceiver, noisy);
    }

    private final android.content.BroadcastReceiver noisyReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!playing) return;
            // (paused by a call when the headphones went: the call's end mustn't start reading out loud on the speaker)
            pausedForFocus = false;
            if (!paused) { pause(); status("Paused: headphones disconnected.", false); }
        }
    };

    // ---------------------------------------------------------------- PC voice
    Voice voice() { return voice; }
    /** Settings changed (paired, turned on or off): try the PC again straight away. */
    void pcChanged() {
        voice.picker().reset();
        loader.submit(() -> { voice.checkPc(true); main.post(this::state); return null; });
        if (voice.pcLink() == null && !voice.localReady()) warmUp();
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent == null ? null : intent.getAction();
        if (ACT_PLAY.equals(a)) play();
        else if (ACT_PAUSE.equals(a)) pause();
        else if (ACT_TOGGLE.equals(a)) { if (playing && !paused) pause(); else play(); }   // (paused is still "playing": play resumes it)
        else if (ACT_BACK.equals(a)) seek(pos - 1);
        else if (ACT_FWD.equals(a)) seek(pos + 1);
        else if (ACT_STOP.equals(a)) { pause(); dropForeground(true); stopSelf(); }
        return START_NOT_STICKY;
    }

    private volatile boolean destroyed;

    @Override public void onDestroy() {
        destroyed = true;
        // (posted work, e.g. preloading the chapter after next 3 s on, used to make a new background browser after this,
        // which nothing ever closed; and the fetcher's "stopped" answers opened chapters in the dying service)
        main.removeCallbacksAndMessages(null);
        try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) { }
        commands.stop();
        cmdThread.shutdownNow();
        loader.shutdownNow();
        cloudPool.shutdownNow();
        kindleThread.shutdownNow();
        asrThread.shutdownNow();
        if (fetcher != null) fetcher.destroy();
        ahead.cancel();
        if (sayer != null) sayer.destroy();
        waiters.shutdownNow();
        if (beeper != null) beeper.release();
        stopPlayback();
        synth.shutdownNow();
        session.release();
        if (track != null) { track.release(); track = null; }
        if (wake.isHeld()) wake.release();
        if (focus != null) { try { audio.abandonAudioFocusRequest(focus); } catch (Exception ignored) { } }
        cloudNow.shutdownNow();
        aheadSender.shutdownNow();
        super.onDestroy();
    }

    void setListener(Listener l) { listener = l; if (l != null) { l.onState(playing, voiceLoading); if (chapter != null) l.onSpeaking(chapter, pos); } }

    // ---------------------------------------------------------------- the voice
    /** Load Kokoro in the background as soon as the app starts, so play is instant. */
    void warmUp() {
        if (voice.localReady() || voiceLoading) return;
        voiceLoading = true;
        status("Getting the voice ready…", false);
        loader.submit(() -> {
            try {
                // a paired PC on the network: no need to load the voice on the phone at all
                if (voice.pcLink() != null && voice.checkPc()) {
                    main.post(() -> { voiceLoading = false; status("", false); state(); });
                    return null;
                }
                if (!Voice.packReady(this)) {
                    main.post(() -> status("Downloading the voice (one time, 354 MB — Wi-Fi is best)…", false));
                    int[] shown = {-1};
                    for (int attempt = 1; ; attempt++) {
                        try {
                            Voice.fetchPack(this, (d, t) -> {
                                int pct = (int) (100 * d / Math.max(1, t));
                                if (pct != shown[0]) { shown[0] = pct; main.post(() -> status("Downloading the voice (one time, 354 MB): " + pct + "%", false)); }
                            });
                            break;
                        } catch (java.io.IOException e) {
                            if (attempt >= 30) throw e;
                            final int wait = Math.min(60, 5 * attempt);
                            main.post(() -> status("Voice download paused (" + e.getMessage() + "). Trying again in " + wait + " s…", false));
                            Thread.sleep(wait * 1000L);
                        }
                    }
                    main.post(() -> status("Getting the voice ready…", false));
                }
                voice.load(this);
                main.post(() -> { voiceLoading = false; status("", false); state(); });
            } catch (Throwable t) {
                Log.e(TAG, "voice load failed", t);
                main.post(() -> { voiceLoading = false; status("The voice couldn't start: " + t.getMessage(), true); state(); });
            }
            return null;
        });
    }
    boolean voiceReady() { return voice.ready(); }
    int threads() { return voice.threads; }

    /** Seconds of speech made per second of work, or 0 if not measured yet. */
    double realtime() { return workSecs > 0.5 ? audioSecs / workSecs : 0; }

    // ---------------------------------------------------------------- settings
    float speed() { return speed; }
    int voiceId() { return sid; }
    void setSpeed(float s) {
        speed = s;
        prefs.edit().putFloat("speed", s).apply();
        AudioTrack t = track;
        Voice.Clip c = current;
        if (t != null && c != null) applyRate(t, c);
    }
    void setVoice(int id) {
        if (id == sid) return;
        sid = id;
        prefs.edit().putInt("voice", id).apply();
        dropClips();
        resay();                                      // say the current sentence again in the new voice
    }
    /** Something about the voice changed (a recorded voice was chosen): make what's ahead again. */
    void restyle() {
        dropClips();
        resay();
    }
    /** Reading: the current sentence again (the clips were dropped). Paused: stays paused, and play starts it afresh
     *  (seek would have started reading aloud: a voice picked in settings while paused). */
    private void resay() {
        if (!playing) return;
        if (!paused) { seek(pos); return; }
        holdPaused();
    }
    /** Paused: the player let go (its queued sound too), still paused at pos; play finds no player and starts from pos. */
    private void holdPaused() {
        long at = pausedAt;
        stopPlayback(false);
        playing = true; paused = true; pausedAt = at;
        state();
    }
        void setAutoNext(boolean on) { autoNext = on; prefs.edit().putBoolean("autoNext", on).apply(); }
    /** minutes > 0: pause after that long; 0: off. */
    void setSleep(int minutes, boolean atChapterEnd) {
        sleepAt = minutes > 0 ? System.currentTimeMillis() + minutes * 60_000L : 0;
        if (track != null) { try { track.setVolume(1f); } catch (Exception ignored) { } }
        stopAtChapterEnd = atChapterEnd;
    }
    long sleepAt() { return sleepAt; }

    /** A short sample in the chosen voice. */
    void preview() {
        if ((!voice.ready() && !cloudAsk()) || playing && !paused) return;
        // (paused: the sample still plays (a voice tapped in Settings while paused was silent); reading stays paused)
        if (playing) holdPaused();
        final int myGen = ++gen;
        synth.submit(() -> {
            String hello = "Hello. This is how I sound when I read your chapters to you.";
            Voice.Clip c;
            if (cloudAsk()) {
                try {
                    countRequest();
                    CloudVoice.Audio a = CloudVoice.speak(prefs.getString("cloudKey", ""), prefs.getString("cloudModel", "gemini-3.8-flash-tts"),
                        prefs.getString("cloudVoice", "Sulafat"), prefs.getString("cloudStyle", CloudVoice.DEFAULT_STYLE), hello, 60_000);
                    c = new Voice.Clip(Voice.trim(a.samples, a.rate), a.rate, 1f, 0);
                    cloudError = "";
                } catch (Exception e) { cloudError = String.valueOf(e.getMessage()); main.post(() -> status("Gemini: " + cloudError, true)); return null; }
            } else c = voice.speak(hello, sid, speed);
            final Voice.Clip clip = c;
            new Thread(() -> { AudioTrack t = ensureTrack(clip.rate); t.play(); writeClip(t, clip, myGen); }).start();
            return null;
        });
    }

    /** Says exactly this, now (trying out how a word should sound). */
    void sampleRaw(String text) {
        if (!voice.ready() && voice.pcLink() == null) return;
        if (playing) stopPlayback();             // (play carries on from the same sentence afterwards)
        final int myGen = ++gen;
        synth.submit(() -> {
            Voice.Clip c = voice.speak(text, sid, speed);
            new Thread(() -> { AudioTrack t = ensureTrack(c.rate); t.play(); writeClip(t, c, myGen); }).start();
            return null;
        });
    }

    /** The pronunciation fixes changed: what the voice says is worked out again, and the rest of the chapter re-made. */
    void refreshSay() {
        final Chapter ch = chapter;
        if (ch == null) return;
        // Gemini's recording of this chapter is matched to its words: changing them would cost
        // another request, so with Gemini the fix starts with the next chapter
        if (cloudOn() && !"kindle".equals(ch.site)) { status("Saved. With Gemini it applies from the next chapter.", false); return; }
        kindleThread.submit(() -> {
            java.util.List<Chapter.Chunk> now = new java.util.ArrayList<>(ch.chunks);
            java.util.List<Chapter.Chunk> again = spokenKeepAll(now);
            if (again == null) return null;
            main.post(() -> {
                if (chapter != ch) return;
                for (int i = 0; i < again.size() && i < ch.chunks.size(); i++) ch.chunks.set(i, again.get(i));
                boolean was = playing && !paused;
                dropClips();
                if (was) seek(pos);
                status("Pronunciation updated.", false);
            });
            return null;
        });
    }

    /** Like spoken(), but one for one (nothing dropped), or null if it couldn't. */
    private java.util.List<Chapter.Chunk> spokenKeepAll(java.util.List<Chapter.Chunk> in) {
        if (sayer == null) sayer = new Sayer(this);
        java.util.List<String> texts = new java.util.ArrayList<>();
        for (Chapter.Chunk c : in) texts.add(c.text);
        java.util.List<String> said = sayer.say(texts, prefs.getString("fixes", ""), prefs.getBoolean("tidy", true));
        if (said == texts) return null;
        java.util.List<Chapter.Chunk> out = new java.util.ArrayList<>();
        for (int i = 0; i < in.size(); i++) out.add(new Chapter.Chunk(in.get(i).block, in.get(i).text, said.get(i).trim().isEmpty() ? in.get(i).say : said.get(i)));
        return out;
    }

    // ---------------------------------------------------------------- chapter + position
    Chapter chapter() { return chapter; }
    int pos() { return pos; }
    boolean isPlaying() { return playing; }

    /** A chapter arrived from the page. play: keep reading (after a page turn, or the user pressed play). */
    void setChapter(Chapter ch, int startAt, boolean play) { setChapter(ch, startAt, play, null); }

    /** premade: sentences of this chapter already made (the start of the next chapter, made ahead). */
    private void setChapter(Chapter ch, int startAt, boolean play, Map<Integer, Future<Voice.Clip>> premade) {
        stopPlayback();
        // (another chapter opened during a call: the call ending mustn't start reading it. Not Kindle's own next page or
        // reopened book, which goes on after the call as before)
        if (!"kindle".equals(ch.site)) pausedForFocus = false;
        if (chapter != ch) { heardSrc.clear(); chapterStart = ""; chapterFirstFor = -1; }
        chapter = ch;
        heardIdx = -1;
        heardTiming = null; timings.clear();
        pos = Math.max(0, Math.min(startAt, ch.size() - 1));
        dropClips();
        if (premade != null && startAt == 0) synchronized (clips) { clips.putAll(premade); }
        updateMetadata();
        if (listener != null) listener.onSpeaking(chapter, pos);
        if (play) play(); else state();
        // (a chapter with a recording (the PC's, or made ahead) opened paused: it's unpacked meanwhile, ready for play)
        if (!play && !"kindle".equals(ch.site)) { final int want = sid; waiters.submit(() -> { try { BookAudio.warm(this, ch, want); } catch (Throwable e) { Log.w(TAG, "book: warm", e); } return null; }); }
        if (!play) premakeStart(ch);
        aheadAfter(ch);
    }

    /**
     * A chapter opened paused (tapped in the list, the app reopened where it was left, the next-chapter button while
     * paused): after a moment its first sentences are made, cut as play's quick start cuts them, so play starts at once.
     * Not on Kindle (its pages), with Gemini (each request is one of the day's few), in reading mode, before the voice is
     * loaded, or for a chapter with a recording on the phone (BookAudio.warm unpacks that). Only if it's still the chapter
     * open, paused at the same sentence, after 1.5 s: pages flicked through make nothing.
     */
    private void premakeStart(Chapter ch) {
        if ("kindle".equals(ch.site) || geminiReads(ch)) return;
        final int at = pos, want = sid;
        waiters.submit(() -> {
            try {
                Thread.sleep(1500);
                if (chapter != ch || playing || pos != at || quiet) return null;
                if (BookAudio.covers(this, ch, at, want)) return null;
                main.post(() -> {
                    if (chapter != ch || playing || pos != at || quiet || sid != want || geminiReads(ch)) return;
                    if (!voice.localReady() && voice.pcLink() == null) return;
                    synchronized (clips) { if (clips.containsKey(at)) return; }
                    Log.i("LoudbookTest", "opened paused: making sentence " + at + " and the next ahead, for play");
                    quickNext = at; quickRamp = new KindleText.Ramp();
                    // (the first two, and on while the quick start still cuts (a title, then a short sentence): play went on
                    //  to a long third sentence made whole, seconds of silence, where a quick start from nothing cut it)
                    for (int k = 0; at + k < ch.size() && k < READ_AHEAD && (k < 2 || quickRamp != null); k++) clipFor(at + k);
                    quickRamp = null;
                });
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            catch (Throwable e) { Log.w(TAG, "premake start", e); }
            return null;
        });
    }

    /** Back/forward a sentence (the notification, headphones, the player's buttons, a voice command): reading goes on
     *  reading from there; paused stays paused there (seek started reading aloud) and play starts that sentence. */
    void step(int i) {
        Chapter ch = chapter;
        if (ch == null) return;
        // (Kindle as before: its highlight and page turns follow the sentence being heard (heardIdx), which only a player moves)
        if (!(playing && paused) || "kindle".equals(ch.site)) { seek(i); return; }
        long at = pausedAt;
        stopPlayback(false);
        pos = Math.max(0, Math.min(i, ch.size() - 1));
        playing = true; paused = true; pausedAt = at;    // (play finds no player and starts from pos, as after resay)
        saveProgress();
        Log.i("LoudbookTest", "step to " + pos + " while paused: stays paused");
        if (listener != null) listener.onSpeaking(ch, pos);
        state();
    }

    void seek(int i) {
        if (chapter == null) return;
        boolean was = playing;
        stopPlayback(!was);                  // (reading on: no "stopped" in between for the car and the lock screen)
        pos = Math.max(0, Math.min(i, chapter.size() - 1));
        saveProgress();
        if (listener != null) listener.onSpeaking(chapter, pos);
        if (was) { play(); if (!playing) state(); } else state();
    }

    // ---------------------------------------------------------------- reading mode (text only)
    /** Reading mode: nothing runs that isn't needed to show the page: no voice loading, no listening for voice commands,
     *  nothing made ahead. Reading aloud (a headset button, say) still works: it loads the voice then. */
    private volatile boolean quiet;
    boolean isQuiet() { return quiet; }
    void setQuiet(boolean on) {
        quiet = on;
        // (only the automatic next-chapters job stops: a whole book asked for on the Audiobooks page carries on)
        if (on) { if (playing && !paused) pause(); if (ahead.bookName().isEmpty()) ahead.cancel(); }
        else warmUp();
        updateListening();
    }

    // ---------------------------------------------------------------- playing
    void play() {
        if (chapter == null) { resumeLast(); return; }
        if (!voice.localReady() && voice.pcLink() == null) warmUp();   // (not loaded yet after reading mode; nothing if it's ready)
        if (track != null) { try { track.setVolume(1f); } catch (Exception ignored) { } }       // (after a sleep-timer fade)
        // (resume only if the player is still there: the sleep timer pauses and ends it, and play then gave the half second
        // left in the speaker's buffer, then silence, still showing "playing")
        if (playing && paused) {
            Thread pl = player;
            if (pl != null && pl.isAlive()) {
                // (focus again: it was lost to another app while paused, and both played at once, then a call didn't pause it)
                if (!requestFocus()) {
                    int mode = audio.getMode();
                    if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) {
                        status("A call is using the audio.", true);
                        return;
                    }
                }
                // (after a minute or more away, the sentence paused in again from its start, and after half an hour the
                //  one before it too, to pick up the thread; not on Kindle, whose pages follow the player)
                Chapter cp = chapter;
                int back = cp == null || "kindle".equals(cp.site) || pausedAt <= 0 ? -1 : Rewind.sentencesBack(System.currentTimeMillis() - pausedAt);
                if (back < 0) { paused = false; if (track != null) track.play(); state(); return; }
                int from = Math.max(0, Math.min(pos, cp.size() - 1) - back);
                Log.i("LoudbookTest", "play after " + (System.currentTimeMillis() - pausedAt) / 1000 + " s paused: from sentence " + from + " (was " + pos + ")");
                stopPlayback(false);
                pos = from; offsetIdx = -1;
            } else {
                // (the sleep timer ended the player: the unheard end of its last sentence is flushed, or it played, then the
                // sentence again from its start)
                stopPlayback();
            }
        }
        if (playing) return;
        playing = true; paused = false;
        // the notification first: Android 15 only gives the audio to an app on screen or one with
        // a reading notification up (Kindle's button starts reading while Kindle is on screen)
        goForeground();
        if (!requestFocus()) {
            int mode = audio.getMode();
            if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE) {
                playing = false;
                status("A call is using the audio.", true);
                state();
                return;
            }
            Log.w(TAG, "audio focus refused; reading anyway");
            Log.i("LoudbookTest", "audio focus refused; reading anyway");
        }
        preloadNext(chapter);
        pcAhead();
        if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L);
        final int myGen = ++gen;
        playAt = System.currentTimeMillis();
        if (offsetIdx != pos) offsetIdx = -1;
        { Chapter ch0 = chapter; int p0 = Math.max(0, Math.min(pos, ch0.size() - 1));
          String line = "play: sentence " + pos + " \"" + (ch0.size() > 0 ? clip40(ch0.chunks.get(p0).text) : "") + "\" of " + ch0.title + (geminiReads(ch0) ? " (Gemini)" : "");
          if (offsetIdx == pos) trail(line); else trailStart(line); }
        // (Gemini: the recogniser that finds the sentences, loaded now rather than when the request goes)
        if (cloudOn() && !asr.loaded()) asrThread.submit(() -> { asrReady(); return null; });
        quickNext = pos; quickRamp = new KindleText.Ramp();
        player = new Thread(() -> loop(myGen), "loudbook-player");
        player.start();
        state();
    }

    void pause() {
        if (!playing) return;
        pausedForFocus = false;          // (his own pause: a call ending mustn't start reading again; the focus listener sets it after)
        paused = true;
        pausedAt = System.currentTimeMillis();
        if (track != null) track.pause();
        state();
        saveProgress();
    }

    boolean isPaused() { return paused; }
    long pausedAt() { return pausedAt; }
    private volatile long pausedAt;
    /** Reading, or paused in a way that will go on soon (a call took the sound; paused in the last 10 minutes): an update
     *  mustn't restart the app now. (It installed on leaving the app during a call: the service was killed, no reading after.) */
    boolean holdsUpdate() { return playing && (!paused || pausedForFocus || System.currentTimeMillis() - pausedAt < 10 * 60_000); }

    private void stopPlayback() { stopPlayback(true); }
    /** publish false: the caller sets the state again straight after (paused, a sentence on): no "stopped" in between for
     *  the notification, the media session (cars, headphones) and the screen. */
    private void stopPlayback(boolean publish) {
        gen++;
        playing = false; paused = false;
        AudioTrack t = track;
        if (t != null) { try { t.pause(); t.flush(); } catch (Exception ignored) {} framesWritten = 0; }
        Thread p = player;
        if (p != null) { p.interrupt(); prevPlayer = p; }
        player = null;
        if (wake.isHeld()) wake.release();
        if (publish) state();
    }

    /** Forgets every sentence made or being made (new chapter, voice or engine). */
    private void dropClips() {
        synchronized (clips) {
            for (Future<Voice.Clip> f : clips.values()) f.cancel(false);
            for (Future<Voice.Clip> f : fills.values()) f.cancel(false);
            for (java.util.List<Future<Voice.Clip>> l : rests.values()) for (Future<Voice.Clip> f : l) f.cancel(false);
            clips.clear(); fills.clear(); rests.clear(); restText.clear(); restHow.clear(); phoneRead.clear(); clipsGen++; filling = false;
            srcOf.clear(); clipOffset.clear();
            book = null;
        }
    }

    private Future<Voice.Clip> clipFor(int i) {
        synchronized (clips) {
            Future<Voice.Clip> f = clips.get(i);
            if (f != null) return f;
            final Chapter ch = chapter;
            final int want = sid; final float sp = speed;
            if (ch == null || i < 0 || i >= ch.size()) return null;
            final String text = ch.chunks.get(i).say;
            if (BookAudio.covers(this, ch, i, want)) {
                // made ahead on the phone (AheadMaker), or a book chapter the PC recorded (BookPages): this sentence from
                // that recording; the voice if that fails
                final int at = i;
                f = synth.submit(() -> {
                    Voice.Clip c = BookAudio.clip(this, ch, at, want);
                    return learned(c != null ? c : makeVoiced(ch, at, text, want, sp), want);
                });
                clips.put(i, f);
                return f;
            }
            if (cloudOn() && !"kindle".equals(ch.site) && !"text".equals(ch.site)) {
                // Gemini: the chapter is recorded in one request; each sentence is cut from it
                final int idx = i;
                f = waiters.submit(() -> {
                    try {
                        for (int tries = 0; tries < 4; tries++) {
                            GeminiBook b = bookFor(ch);
                            if (b.has(idx)) return learned(b.clip(idx), want);
                            // before the part Gemini recorded (you started further in, then went
                            // back): the other voice reads it, so it doesn't use up a request,
                            // unless the setting says to record it too
                            int first = b.firstHave(ch.size());
                            if (first > idx && !prefs.getBoolean("gemBackfill", false) && !covered(ch, idx)) {
                                // (in turn, near when it's heard: a request that starts meanwhile can still take it.
                                // These used to be made all at once, every sentence read ahead at the same time,
                                // when the first request started further on: the next sentence took a minute)
                                Voice.Clip pc = phoneInTurn(ch, idx, () -> b.has(idx) || covered(ch, idx));
                                if (pc == null) continue;
                                if (idx == pos && !filling) main.post(() -> status("Gemini didn't record this part (you started further on). The regular voice reads it.", false));
                                return pc;
                            }
                            // a sentence or two Gemini left out in the middle of a recording (or that
                            // couldn't be told apart in it): the phone's voice reads it, rather than a
                            // request just for it (each one costs one of the day's few, and a wait)
                            int after = b.nextHave(idx, ch.size());
                            if (first >= 0 && first < idx && after < ch.size() && after - idx <= 3 && !covered(ch, idx)) {
                                Log.i("LoudbookTest", "gemini: sentence " + idx + " isn't in the recording; the phone's voice reads it");
                                phoneRead.add(idx);
                                return learned(makeVoiced(ch, idx, text, want, sp), want);
                            }
                            // the request that covers it (its sentences are ready one by one as it arrives)
                            Future<?> rec = recording(ch, b, idx);
                            while (!rec.isDone() && !b.has(idx)) Thread.sleep(120);
                            if (rec.isDone()) rec.get();
                        }
                        throw new IOException("Gemini didn't record this sentence");
                    } catch (java.util.concurrent.ExecutionException | IOException e) {
                        // Google failed: another voice reads it (in turn, not every sentence ahead at once)
                        if (chapter == ch) { Voice.Clip pc = phoneInTurn(ch, idx, () -> false); if (pc != null) return pc; }
                        phoneRead.add(idx);
                        return learned(makeHere(text, want, sp), want);
                    }
                });
                clips.put(i, f);
                return f;
            }
            final int at = i;
            KindleText.Ramp ramp = quickRamp;
            if (ramp != null && i != quickNext) { quickRamp = ramp = null; }      // (not in order: a clip was there already)
            if (ramp != null) {
                // (reading starts here: the first sentences are cut into pieces that each take less time to make than the one
                //  before takes to say, the first one short, so the first words come in about a second and nothing waits after
                //  them (a long sentence, or the chapter's title then a 200-letter piece, was made whole first: seconds of
                //  silence). As Kindle's page starts do (KindleText.Ramp). Not with the PC's voice)
                quickNext++;
                java.util.List<String> ps = voice.pcLink() != null || "kindle".equals(ch.site) ? null : ramp.pieces(KindleText.sentencesIn(text));
                if (ps == null || ramp.said() >= 200) quickRamp = null;
                // (with the second voice: only a piece all in one voice (the reader's, or all a character's words) is cut; one
                //  with quotes in it is made whole, as its parts are told apart over the whole of it)
                int pv = want;
                if (ps != null && ps.size() > 1 && twoVoices()) {
                    java.util.List<String[]> parts = Dialogue.split(text, Dialogue.openAt(ch, i), Dialogue.singles(ch, i), Dialogue.after(ch, i), Dialogue.dashes(ch, i));
                    if (parts.size() != 1) ps = null;
                    else if ("q".equals(parts.get(0)[1])) pv = dialogueVoice(want);
                }
                if (ps != null && ps.size() > 1) {
                    Log.i("LoudbookTest", "quick start: sentence " + i + " in " + ps.size() + " pieces, first " + ps.get(0).length() + " of " + text.length() + " letters");
                    final String head = ps.get(0);
                    final int v = pv;
                    f = synth.submit(() -> learned(makeHere(head, v, sp), want));
                    java.util.List<Future<Voice.Clip>> more = new ArrayList<>();
                    for (int k = 1; k < ps.size(); k++) { final String piece = ps.get(k); more.add(synth.submit(() -> learned(makeHere(piece, v, sp), want))); }
                    rests.put(i, more); restText.put(i, ps); restHow.put(i, new float[]{v, sp});
                    clips.put(i, f);
                    return f;
                }
            }
            f = synth.submit(() -> learned(makeVoiced(ch, at, text, want, sp), want));
            clips.put(i, f);
            return f;
        }
    }

    /** play() started reading: the first sentences' clips, asked for in order from quickNext, are cut by this (quick start). */
    private volatile KindleText.Ramp quickRamp;
    private volatile int quickNext = -1;
    /** A sentence made in pieces: its clip in clips is the first piece; these are the rest, played straight after it. */
    private final Map<Integer, java.util.List<Future<Voice.Clip>>> rests = new java.util.concurrent.ConcurrentHashMap<>();
    /** Letters in sentence i's first piece, or dflt (read once: dropClips may clear the map meanwhile, on the main thread). */
    private int headLetters(int i, int dflt) { java.util.List<String> t = restText.get(i); return t != null && !t.isEmpty() ? t.get(0).length() : dflt; }
    /** Such a sentence's pieces of text (its mark is stretched over the rest by letters until the rest is made). */
    private final Map<Integer, java.util.List<String>> restText = new java.util.concurrent.ConcurrentHashMap<>();
    /** Such a sentence's voice and speed {voice, speed} (a piece made again is made in them: a quote's second voice). */
    private final Map<Integer, float[]> restHow = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The rest of sentence i after its first piece (quick start), each piece written as it's made; then the sentence is
     * timed on all of it (the highlight) and kept whole, so going back to it plays all of it. hm: the first piece's mark.
     * false: stopped (a new reading began).
     */
    private boolean streamRest(int i, Voice.Clip head, long[] hm, AudioTrack t, int myGen, Chapter ch, java.util.ArrayDeque<long[]> marks) {
        java.util.List<Future<Voice.Clip>> more = rests.get(i);
        if (more == null) return true;
        java.util.List<float[]> got = new ArrayList<>();
        got.add(head.samples);
        int total = head.samples.length;
        boolean whole = true;
        java.util.List<String> texts = restText.get(i);
        int n = 0;
        for (Future<Voice.Clip> f0 : more) {
            n++;
            Future<Voice.Clip> f = f0;
            Voice.Clip c = null;
            boolean again = false;
            while (gen == myGen) {
                try { c = f.get(20, java.util.concurrent.TimeUnit.MILLISECONDS); break; }
                catch (java.util.concurrent.TimeoutException te) { heard(ch, marks, myGen); }
                catch (Exception e) {
                    // (dropped while this sentence played, with reading going on (a pronunciation update or Gemini switched
                    //  while paused), or it failed once: the piece is made again, as the loop does for a whole sentence, in the
                    //  sentence's own voice (a quote's second voice); it was skipped, and a failed one cut every replay short)
                    if (e instanceof InterruptedException) { Thread.currentThread().interrupt(); break; }   // (stopped)
                    if (!(e instanceof java.util.concurrent.CancellationException)) Log.w(TAG, "quick start: a piece failed", e);
                    String piece = texts != null && n < texts.size() ? texts.get(n) : null;
                    if (again || piece == null) break;
                    again = true;
                    float[] how = restHow.get(i);
                    final int want = sid, pv = how != null ? (int) how[0] : want; final float sp = how != null ? how[1] : speed;
                    f = synth.submit(() -> learned(makeHere(piece, pv, sp), want));
                }
            }
            if (gen != myGen) return false;
            if (c == null || c.rate != head.rate) { whole = false; break; }
            // (a piece after a sentence's end: the breath the voice takes between sentences in one go, a quarter second)
            String before = texts != null && n - 1 < texts.size() ? texts.get(n - 1) : "";
            if (before.matches("(?s).*[.!?\u2026][\"\u201d\u2019)]?\\s*")) {
                Voice.Clip gap = new Voice.Clip(new float[head.rate / 4], head.rate, c.madeAt, 0);
                if (!stream(t, gap, myGen, ch, marks)) return false;
                got.add(gap.samples); total += gap.samples.length;
            }
            if (!stream(t, c, myGen, ch, marks)) return false;
            got.add(c.samples); total += c.samples.length;
        }
        float[] all = new float[total];
        int o = 0;
        for (float[] x : got) { System.arraycopy(x, 0, all, o, x.length); o += x.length; }
        Voice.Clip joined = new Voice.Clip(all, head.rate, head.madeAt, head.ms).from(head.src);
        SpeechTiming st = null;
        // (cut short: not timed as if it were the whole sentence)
        if (whole) try { st = SpeechTiming.of(ch.chunks.get(i).text, ch.chunks.get(i).say, all, head.rate); timings.put(i, st); } catch (Throwable e) { timings.remove(i); }
        else timings.remove(i);
        // (the highlight: the mark covers the whole sentence now, timed by its sound)
        hm[2] = total; if (st != null) hm[3] = 1;
        if (heardIdx == i && heardStart == hm[0]) { heardLen = total; heardTiming = st; }
        synchronized (clips) {
            if (whole) {
                rests.remove(i); restText.remove(i); restHow.remove(i);
                if (clips.containsKey(i)) clips.put(i, java.util.concurrent.CompletableFuture.completedFuture(joined));
            } else if (rests.get(i) == more) {
                // (a piece failed twice: forgotten, so going back to the sentence makes it again whole; kept, every replay
                //  stopped at the same failed piece)
                rests.remove(i); restText.remove(i); restHow.remove(i); clips.remove(i);
                for (Future<Voice.Clip> x : more) x.cancel(false);
            }
        }
        Log.i("LoudbookTest", "quick start: sentence " + i + " played in " + got.size() + " pieces" + (whole ? "" : " (cut short: a piece failed)"));
        if (st != null) Log.i("LoudbookTest", "timing " + i + " (whole, " + got.size() + " pieces): speech " + st.speechStart * 1000 / head.rate + "-" + st.speechEnd * 1000 / head.rate + " ms of " + total * 1000L / head.rate + ", " + st.matched + " of " + SpeechTiming.breaks(ch.chunks.get(i).text).size() + " pauses matched");
        return true;
    }

    /** Sentences of a Gemini chapter that the phone's voice read instead (so the log and status say so). */
    private final java.util.Set<Integer> phoneRead = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The phone's voice for sentence idx of a Gemini chapter, made in turn: once reading is within
     * two sentences of it, on the one voice thread, so the sentence about to be heard never waits
     * behind the ones after it. null: stop() came true meanwhile (Gemini has it after all).
     */
    private Voice.Clip phoneInTurn(Chapter ch, int idx, java.util.function.BooleanSupplier stop) throws Exception {
        while (idx > pos + 2 && chapter == ch && !stop.getAsBoolean()) Thread.sleep(150);
        if (chapter != ch) throw new java.util.concurrent.CancellationException();
        // (already read: the waiter only got here once its request was done. Making it again took
        // the phone's voice away from the sentences still to come)
        if (idx < pos - 1) throw new java.util.concurrent.CancellationException();
        if (stop.getAsBoolean()) return null;
        if (phoneRead.add(idx)) Log.i("LoudbookTest", "gemini: sentence " + idx + " isn't recorded; the phone's voice reads it");
        Future<Voice.Clip> f = fillFor(ch, idx);
        return f != null ? f.get() : null;
    }

    private Voice.Clip learned(Voice.Clip c, int want) {
        if (commands.loaded()) cmdThread.submit(() -> commands.learnReader(want, c.samples, c.rate));
        return c;
    }

    // ---------------------------------------------------------------- dialogue in a second voice
    /** The voice for what characters say, when that's on (one that contrasts with the reader's). */
    int dialogueVoice(int narrator) {
        int d = prefs.getInt("dialogueVoice", -1);
        if (d >= 0 && d != narrator) return d;
        boolean narratorFemale = narrator <= 10 || (narrator >= 20 && narrator <= 23);
        return narratorFemale ? 16 : 3;                        // Michael, or Heart
    }

    /** A sentence, with the parts in quotes said in the dialogue voice when that's on. */
    private Voice.Clip makeVoiced(Chapter ch, int i, String text, int want, float sp) throws Exception {
        // (while reading: the PC is waited on only until what's queued has played, plus a few seconds, 7 s at least, then
        // the phone's voice reads this sentence: a chapter's first sentence waited up to half a minute for a busy PC. The
        // parts of a sentence with a second voice share the one deadline. See Voice.speak)
        boolean reading = ch == chapter && playing && !paused;
        long wait = Math.min(Voice.PC_WAIT_MS, Math.max(PC_WAIT_NOW_MS, Math.round(queuedSecs() * 1000) + 4000));
        deadline.set(reading ? System.currentTimeMillis() + wait : 0L);
        try {
            if (!twoVoices()) return makeHere(text, want, sp);
            return makeVoicedParts(ch, i, text, want, sp);
        } finally { deadline.set(0L); }
    }
    /** Set on the voice thread while reading: when the sentence being made is needed by (0: no hurry). */
    private final ThreadLocal<Long> deadline = ThreadLocal.withInitial(() -> 0L);
    static final int PC_WAIT_NOW_MS = 7000;
    private int pcWait() {
        long d = deadline.get();
        return d == 0 ? Voice.PC_WAIT_MS : (int) Math.max(1500, Math.min(Voice.PC_WAIT_MS, d - System.currentTimeMillis()));
    }
    private Voice.Clip makeVoicedParts(Chapter ch, int i, String text, int want, float sp) throws Exception {
        return makeParts(text, Dialogue.openAt(ch, i), Dialogue.singles(ch, i), Dialogue.after(ch, i), Dialogue.dashes(ch, i), want, sp);
    }
    /** The second voice is on (not with a recorded PC voice). */
    private boolean twoVoices() { return prefs.getBoolean("dualVoice", false) && prefs.getString("pcVoice", "").isEmpty(); }
    /** A sentence with its quoted parts in the dialogue voice: open = a quote is open from before it; singles = 'single quotes'. */
    private Voice.Clip makeParts(String text, boolean open, boolean singles, boolean dashes, int want, float sp) throws Exception { return makeParts(text, open, singles, "", dashes, want, sp); }
    /** dashes: the paragraph sets speech off with dashes (—No sé —dijo él.), see Dialogue.dashes. */
    private Voice.Clip makeParts(String text, boolean open, boolean singles, String after, boolean dashes, int want, float sp) throws Exception {
        java.util.List<String[]> parts = Dialogue.split(text, open, singles, after, dashes);
        int other = dialogueVoice(want);
        if (parts.size() == 1) return makeHere(text, "q".equals(parts.get(0)[1]) ? other : want, sp);
        StringBuilder kinds = new StringBuilder();                // (q: a character's words, n: the reader's; kindle-test checks them)
        for (String[] p : parts) kinds.append(kinds.length() > 0 ? " " : "").append(p[1]);
        Log.i("LoudbookTest", "two voices: " + parts.size() + " parts, characters in voice " + other + ": " + text.substring(0, Math.min(40, text.length())) + " [" + kinds + "]");
        java.util.List<Voice.Clip> clips = new java.util.ArrayList<>();
        // (one sentence, one PC: a better one that comes back is used from the next sentence on)
        try { for (String[] p : parts) { clips.add(makeHere(p[0], "q".equals(p[1]) ? other : want, sp)); voice.midSentence.set(true); } }
        finally { voice.midSentence.set(false); }
        return Voice.join(clips, 0.08);
    }

    // ---------------------------------------------------------------- made ahead (AheadMaker)
    final AheadMaker ahead = new AheadMaker(this);
    /** One sentence for AheadMaker, on the voice thread (after whatever reading is waiting for). */
    Voice.Clip makeAhead(Chapter ch, int i, int want, float sp) throws Exception {
        final String text = ch.chunks.get(i).say;
        // (the voice may not be loaded: reading mode, or nothing read yet. Waited for here, not on the voice thread, where
        // makeHere's wait had no end and held the reader's own sentences up behind it)
        if (!voice.ready()) {
            main.post(this::warmUp);
            long until = System.currentTimeMillis() + 10 * 60_000L;
            while (!voice.ready()) {
                if (System.currentTimeMillis() > until) throw new java.io.IOException("the voice didn't load");
                Thread.sleep(250);
            }
        }
        return synth.submit(() -> makeVoiced(ch, i, text, want, sp)).get();
    }
    /** Making audio ahead runs in the foreground (with the reading notification) so it carries on with the screen off. */
    void holdForeground() { goForeground(); }
    /** The setting "Make audio ahead": the next few chapters after this one. */
    void aheadAfter(Chapter ch) {
        if (ch == null || quiet || !prefs.getBoolean("aheadOn", false) || "kindle".equals(ch.site) || "text".equals(ch.site)) return;
        ahead.after(ch, prefs.getInt("aheadChapters", 3));
    }

    /** A sentence from the PC or the phone (not Gemini). */
    private Voice.Clip makeHere(String text, int want, float sp) throws Exception {
        {
            {
                Voice.Clip c = null;
                for (int attempt = 0; c == null; attempt++) {
                    while (!voice.ready()) Thread.sleep(100);        // first run: model still loading
                    try { c = voice.speak(text, want, sp, pcWait()); }
                    catch (Voice.NeedLocal e) {                       // the PC dropped out: switch to the phone
                        if (attempt >= 2) throw e;
                        main.post(() -> { status("Can't reach your PC. Using the phone's voice…", false); warmUp(); });
                        Thread.sleep(300);
                    }
                }
                audioSecs += c.seconds(); workSecs += c.ms / 1000.0;
                Log.i("LoudbookTest", "voice: " + text.length() + " letters in " + c.ms + " ms (" + Math.round(c.seconds() * 10) / 10.0 + " s of speech)");
                return c;
            }
        }
    }

    // ---------------------------------------------------------------- Kindle
    private volatile KindleText kt;
    private volatile String kindleSig = "";
    private volatile boolean kindleBusy, kindleEnded;
    private final ExecutorService kindleThread = Executors.newSingleThreadExecutor();

    boolean readingKindle() { Chapter c = chapter; return c != null && "kindle".equals(c.site); }
    /** Kindle was read to the end of the book (or of what could be turned to). */
    boolean kindleDone() { return readingKindle() && kindleEnded && !playing; }

    /** The sentences of the Kindle page on screen now: [from, to) in the chapter. */
    private volatile int kindleFrom = 0, kindleTo = Integer.MAX_VALUE;
    /** The sentence being heard, its first frame and its length, for the highlight on Kindle's page. */
    private volatile long heardStart, heardLen;
    private volatile int heardIdx = -1;
    /** How the voice moves through the sentence being heard (from its own pauses), if known; and each queued sentence's. */
    private volatile SpeechTiming heardTiming;
    private final java.util.Map<Integer, SpeechTiming> timings = new java.util.concurrent.ConcurrentHashMap<>();

    /** How far through the sentence being heard the voice is (0..1), by the sound's own pauses when known. */
    private float heardFrac(AudioTrack t) {
        long head = t.getPlaybackHeadPosition() & 0xffffffffL;
        SpeechTiming st = heardTiming;
        if (st != null) return st.fracAt(head - heardStart);
        return heardLen > 0 ? Math.max(0f, Math.min(1f, (head - heardStart) / (float) heardLen)) : 0f;
    }

    /** For the highlight on a web page: {sentence being heard, how far through it (0..1)}; null if nothing is. */
    float[] now() {
        AudioTrack t = track;
        int i = heardIdx;
        if (t == null || i < 0 || !playing) return null;
        return new float[]{i, heardFrac(t)};
    }

    /** For the highlight: {sentence, how far through it (0..1), page's first sentence, page's end}. */
    float[] kindleNow() {
        AudioTrack t = track;
        int i = heardIdx;
        if (t == null || i < 0) return null;
        return new float[]{i, heardFrac(t), kindleFrom, kindleTo};
    }

    /** For the tests: the page's paragraphs and the sentences made of them (ends only). */
    private static void logKindle(String what, java.util.List<String> paras, java.util.List<Chapter.Chunk> chunks) {
        for (int i = 0; i < paras.size(); i++) Log.i("LoudbookTest", "kindle " + what + " para " + i + ": " + ends(paras.get(i)));
        for (int i = 0; i < chunks.size(); i++) Log.i("LoudbookTest", "kindle " + what + " sentence " + i + ": " + ends(chunks.get(i).text));
    }
    private static String ends(String t) { return t.length() <= 70 ? "[" + t + "]" : "[" + t.substring(0, 30) + " … " + t.substring(t.length() - 35) + "] (" + t.length() + ")"; }

    /** The sentence that runs over the page break (if Kindle shared how the next page starts), and how far into it the next page starts (0..1); -1 if none. */
    private volatile int splitIdx = -1;
    private volatile float splitFrac;
    private volatile boolean splitTurned;
    /** splitIdx and splitTurned change together under this: the player marking the old split as turned just as the kindle
     *  thread set up the new page's split used to mark the new page as turned too (it then never turned: "End of chapter"). */
    private final Object splitLock = new Object();
    private float addBridge(java.util.List<Chapter.Chunk> list, Chapter.Chunk bridge, KindleText kt) {
        if (bridge == null) return -1;
        java.util.List<Chapter.Chunk> said = spoken(java.util.Collections.singletonList(bridge));
        if (said.isEmpty()) return -1;
        list.add(said.get(0));
        float f = Math.max(0.05f, Math.min(0.98f, kt.bridgeHead / (float) Math.max(1, bridge.text.length())));
        Log.i("LoudbookTest", "kindle: sentence over the page break, next page from " + Math.round(f * 100) + "%: " + ends(bridge.text));
        return f;
    }

    /** Starts reading the page open in Kindle (from KindleService's button); letter: where on the page to start (0 = the top). */
    void startKindle(KindleService.Page p, int letter) { startKindle(p, letter, null); }
    /** lead: the sentence paused in, when the page may start with its end (see KindleLayout.leadCover): it's read whole. */
    void startKindle(KindleService.Page p, int letter, String lead) {
        // (the reading going on now mustn't turn Kindle's page any more: this page is the one to be read. Until the new
        // chapter is set below, the old reading still runs with the new kt, see kindleMore)
        kindleCh = null;
        kt = new KindleText(prefs.getString("fixes", ""));
        final android.content.Context app = getApplicationContext();
        KindleText.dictionary = w -> Voice.hasWord(app, w);
        java.util.List<Chapter.Chunk> raw = kt.startChunks(p.paragraphs);
        logKindle("start", p.paragraphs, raw);
        kindleSig = p.signature;
        kindleParas = p.paragraphs;
        kindleNext = p.nextStart;
        { Future<Voice.Clip> ah = aheadClip; aheadClip = null; aheadKey = null; pageAheadAsked = null; if (ah != null) ah.cancel(false); }
        kindleEnded = false; kindleBusy = false; kindleHidden = false;
        synchronized (splitLock) { splitIdx = -1; splitTurned = false; }
        final java.util.List<Chapter.Chunk> page = raw;
        final KindleText kts = kt;
        kindleThread.submit(() -> {
          try {
            final Chapter.Chunk bridge = kts.bridge(p.nextStart);            // (may look in the dictionary: not on the main thread)
            java.util.List<Chapter.Chunk> first = new java.util.ArrayList<>(spoken(page));
            float frac = addBridge(first, bridge, kts);
            // the sentence at the place tapped (or the first)
            int at = 0;
            if (letter > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                for (Chapter.Chunk c : first) texts.add(c.text);
                java.util.List<int[]> sp = p.layout(false).spans(texts);
                for (int k = 0; k < sp.size(); k++) if (sp.get(k) != null && sp.get(k)[1] > letter) { at = k; break; }
            }
            if (at > 0) {
                // started mid-page: give the voice a short first piece there too, so it starts sooner
                Chapter.Chunk c = first.get(at);
                java.util.List<String> q = KindleText.quickStart(c.text);
                if (q.size() > 1) {
                    java.util.List<Chapter.Chunk> parts = new java.util.ArrayList<>();
                    for (String t : q) parts.add(new Chapter.Chunk(c.block, t, t));
                    java.util.List<Chapter.Chunk> said = spoken(parts);
                    if (said.size() == q.size()) { first.remove(at); first.addAll(at, said); }
                }
            }
            boolean led = false;
            if (lead != null && letter == 0 && first.size() > 0) {
                java.util.List<String> texts = new java.util.ArrayList<>();
                for (Chapter.Chunk c : first) texts.add(c.text);
                int cover = KindleLayout.leadCover(lead, texts);
                if (cover > 0) {
                    java.util.List<Chapter.Chunk> whole = spoken(java.util.Collections.singletonList(new Chapter.Chunk(first.get(0).block, lead, kts.sayOf(lead))));
                    if (whole.size() == 1) {
                        for (int k = 0; k < cover; k++) first.remove(0);
                        first.add(0, whole.get(0));
                        led = true;
                        Log.i("LoudbookTest", "kindle: the page starts with the end of the sentence paused in: reading it whole (" + cover + " piece" + (cover == 1 ? "" : "s") + ")");
                    }
                }
            }
            if (!led && at == 0 && letter == 0 && first.size() > 1) {
                // the page starts with the end of a word split over the page break ("cumstances which..."): start after it
                Chapter.Chunk c0 = first.get(0);
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(\\p{Ll}{2,})(?=[\\s,;:.!?])").matcher(c0.text);
                java.util.function.Predicate<String> dict = KindleText.dictionary;
                if (m.find() && dict != null) {
                    boolean word = true;
                    try { word = dict.test(m.group(1)); } catch (RuntimeException ignored) { }
                    String rest = c0.text.substring(m.end()).replaceFirst("^[\\s,;:]+", "");
                    if (!word && rest.matches("(?s).*\\p{L}.*")) {
                        java.util.List<Chapter.Chunk> fixed = spoken(java.util.Collections.singletonList(new Chapter.Chunk(c0.block, rest, kts.sayOf(rest))));
                        if (fixed.size() == 1) { first.set(0, fixed.get(0)); Log.i("LoudbookTest", "kindle: the page starts with the end of a split word (\"" + m.group(1) + "\"): starting after it"); }
                    }
                }
            }
            final int startAt = at;
            main.post(() -> {
                Chapter ch = new Chapter("kindle:" + System.currentTimeMillis(), "kindle", p.title.isEmpty() ? "Kindle" : p.title, "Kindle", first);
                Log.i("LoudbookTest", "kindle start: " + p.paragraphs.size() + " paragraphs, " + first.size() + " sentences, from sentence " + startAt + ", title " + p.title);
                kindleFrom = 0; kindleTo = first.size();
                synchronized (splitLock) { splitTurned = false; splitIdx = frac >= 0 ? first.size() - 1 : -1; splitFrac = frac; }
                kindleCh = ch;
                setChapter(ch, startAt, true);
            });
          } catch (Throwable t) {
            // (an error here used to vanish into the executor: the gold button did nothing, and the reading before it, which
            // had already stopped turning pages for this one (kindleCh), ran to the end of its page and stopped)
            Log.e(TAG, "kindle start", t);
            Log.i("LoudbookTest", "kindle start failed: " + t);
            main.post(() -> { if (kt == kts) { stopPlayback(); status("Couldn't start reading this Kindle page (" + t.getClass().getSimpleName() + "). Tap the gold button to try again.", true); } });
          }
            return null;
        });
    }

    /** Reads text shared from another app (not a web page): split into paragraphs and sentences like a Kindle page. */
    void readText(String title, String text) {
        java.util.List<String> paras = new java.util.ArrayList<>();
        for (String p : text.replace("\r", "").split("\n\\s*\n|\n")) if (!p.trim().isEmpty()) paras.add(p.trim());
        if (paras.isEmpty()) return;
        kindleThread.submit(() -> {
            try {
                java.util.List<Chapter.Chunk> raw = new KindleText(prefs.getString("fixes", "")).chunks(paras, true);
                java.util.List<Chapter.Chunk> said = spoken(raw);
                if (said.isEmpty()) { main.post(() -> status("Nothing to read in the shared text.", false)); return null; }
                main.post(() -> {
                    Chapter ch = new Chapter("text:" + System.currentTimeMillis(), "text", title, "Shared text", said);
                    setChapter(ch, 0, true);
                    if (listener != null) listener.onSpeaking(ch, 0);
                });
            } catch (Throwable t) {
                // (it used to vanish into the executor: sharing text did nothing)
                Log.e(TAG, "shared text", t);
                main.post(() -> status("Couldn't read the shared text (" + t.getClass().getSimpleName() + ").", true));
            }
            return null;
        });
    }

    private Sayer sayer;
    /** Kindle sentences as the voice should get them: the same clean-ups as web pages (numbers, "Mr.", Roman numerals...). */
    private java.util.List<Chapter.Chunk> spoken(java.util.List<Chapter.Chunk> in) {
        if (sayer == null) sayer = new Sayer(this);
        java.util.List<String> texts = new java.util.ArrayList<>();
        for (Chapter.Chunk c : in) texts.add(c.text);
        java.util.List<String> said = sayer.say(texts, prefs.getString("fixes", ""), prefs.getBoolean("tidy", true));
        if (said == texts) return in;                                  // (it couldn't: keep the plain text)
        java.util.List<Chapter.Chunk> out = new java.util.ArrayList<>();
        for (int i = 0; i < in.size(); i++) {
            String s = said.get(i);
            if (s.codePoints().anyMatch(Character::isLetterOrDigit)) out.add(new Chapter.Chunk(in.get(i).block, in.get(i).text, s));
        }
        return out;
    }

    /** Turns Kindle's page and adds its sentences to what's being read. */
    private volatile boolean kindleQueued;
    /** The Kindle chapter kt belongs to (null between a new start and its chapter being set): only it turns Kindle's pages. */
    private volatile Chapter kindleCh;
    /** How the next Kindle page starts, if Kindle shares it (KindleService.Page.nextStart). */
    private volatile String kindleNext;
    /** The next page's first piece, made while this page's last sentence is heard ({sid|speed|say}, its clip). */
    private volatile String aheadKey;
    private volatile Future<Voice.Clip> aheadClip;
    private volatile String pageAheadAsked;          // (the nextStart it was last asked for: once per page)
    /**
     * The page ends with its sentence (nothing runs over the break): the page only turns after its last word, and the new
     * page's first words were made only then, their whole making time in silence (with the PC's voice several seconds).
     * When Kindle shares how the next page starts, its first piece is made now, while the last sentence is heard.
     */
    private void makeNextPageAhead(Chapter ch) {
        final KindleText kts = kt;
        final String ns = kindleNext;
        if (kts == null || ns == null || kindleCh != ch || aheadClip != null || ns.equals(pageAheadAsked)) return;
        pageAheadAsked = ns;
        kindleThread.submit(() -> {
            try {
                if (kts != kt || chapter != ch) return null;
                String piece = kts.nextFirstPiece(ns);
                if (piece == null) return null;
                java.util.List<Chapter.Chunk> said = spoken(java.util.Collections.singletonList(new Chapter.Chunk(-1, piece, kts.sayOf(piece))));
                if (said.size() != 1) return null;
                final String say = said.get(0).say;
                // (with the second voice: a new paragraph, so no quote open from before; single quotes or not from its text.
                // After the turn this is checked against the real page, see aheadFor)
                final boolean dual = twoVoices();
                final String nsay = kts.sayOf(ns.replaceAll("\\s+", " ").trim());
                final boolean sg = dual && Dialogue.singles(nsay);
                final boolean dg = dual && !sg && Dialogue.dashes(nsay);
                final int want = sid; final float sp = speed;
                aheadKey = aheadFor(want, sp, dual, false, sg, dg, say);
                aheadClip = synth.submit(() -> learned(dual ? makeParts(say, false, sg, dg, want, sp) : makeHere(say, want, sp), want));
                Log.i("LoudbookTest", "kindle: making the next page's first words ahead: " + clip40(say));
            } catch (Throwable t) { Log.w(TAG, "kindle: next page ahead", t); }
            return null;
        });
    }
    private static String aheadFor(int want, float sp, boolean dual, boolean open, boolean singles, boolean dashes, String say) {
        return want + "|" + sp + "|" + (dual ? "d" + (open ? "o" : "") + (singles ? "s" : "") + (dashes ? "m" : "") : "-") + "|" + say;
    }
    /** The paragraphs on the Kindle screen being read (to tell what's new on the next one). */
    private volatile java.util.List<String> kindleParas;
    /** The page couldn't be turned because Kindle wasn't on screen: turn it when Kindle's back. */
    private volatile boolean kindleHidden;
    /** Waits (paused) while Kindle is away, then turns the page once it's back and reading goes on. false = interrupted. */
    private boolean kindleBack(int myGen, Chapter ch, java.util.ArrayDeque<long[]> marks) {
        while (gen == myGen && kindleHidden && chapter == ch) {
            heard(ch, marks, myGen);
            sleep(200);
            if (gen != myGen || chapter != ch || !kindleHidden) return false;   // (something else is being read now)
            KindleService k = KindleService.me;
            if (paused || k == null || !k.kindleVisible()) continue;
            kindleHidden = false;
            Log.i("LoudbookTest", "kindle: back in Kindle, turning the page now");
            kindleMore(ch);
            long until = System.currentTimeMillis() + 10_000;
            while (gen == myGen && (kindleBusy || !kindleQueued) && System.currentTimeMillis() < until) { heard(ch, marks, myGen); sleep(40); }
        }
        return gen == myGen;
    }
    private void kindleMore(Chapter ch) {
        if (kindleBusy || kindleEnded || kt == null || chapter != ch) return;
        if (kindleCh != ch) {
            // a new reading is starting (startKindle): turning the page now would move Kindle off the page it's about to read
            Log.i("LoudbookTest", "kindle: a new reading is starting; not turning the page for the old one");
            return;
        }
        kindleBusy = true;
        kindleQueued = false;
        // (this reading's own KindleText: if he starts reading another page or book while the page is being turned,
        // startKindle makes a new one, and what this turn finds mustn't go into that one's state, see kts != kt below)
        final KindleText kts = kt;
        kindleThread.submit(() -> {
            try {
                if (chapter != ch || kts != kt) return null;                     // (a new start since)
                KindleService k = KindleService.me;
                final String oldSig = kindleSig;                                   // (the page this turn leaves)
                KindleService.Page p = k == null ? new KindleService.Page() : k.nextPage(oldSig);
                if (p.paragraphs.isEmpty() && k != null && k.kindleVisible() && chapter == ch && kts == kt) {
                    // (one more go after a moment before taking it as the end of the book: Kindle may have been busy)
                    try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
                    Log.i("LoudbookTest", "kindle: the page didn't turn, trying again");
                    p = k.nextPage(oldSig);
                }
                if (kts != kt) {
                    // reading started again (another page or book) while this page was being turned: what was found here is
                    // that new reading's page, not this one's next; it used to go into the new reading's state (its page
                    // signature, sentence carried over the break, "end of the book")
                    Log.i("LoudbookTest", "kindle: a new reading started during the page turn; this turn's page is dropped");
                    // ...but Kindle did turn: if the new reading is of the page before (he tapped while it was turning), turn
                    // back to it, or the new reading read a page that wasn't on screen and its first turn skipped one
                    String newSig = kindleSig;
                    // (only if the new reading is of the page this turn left: not another book, or a page found some other way)
                    if (k != null && !p.paragraphs.isEmpty() && newSig != null && !newSig.equals(p.signature) && newSig.equals(oldSig)) {
                        KindleService.Page b = k.turnBack(p.signature);
                        Log.i("LoudbookTest", "kindle: turned back to the new reading's page: " + (b == null ? "didn't turn" : newSig.equals(b.signature) ? "yes" : "a different page"));
                    }
                    return null;
                }
                if (p.paragraphs.isEmpty() && k != null && !k.kindleVisible()) {
                    // Kindle isn't on screen (he switched apps just as the page ended, or Kindle's own
                    // screens flickered): not the end of the book. Wait, and turn the page once Kindle is
                    // back and reading goes on (leaving Kindle pauses reading by itself, see KindleService)
                    kindleHidden = true;
                    Log.i("LoudbookTest", "kindle: not on screen at the page turn, waiting for it");
                    main.post(() -> status("Kindle isn't on screen, so the page can't be turned. Open it to carry on.", false));
                } else if (p.paragraphs.isEmpty()) {
                    kindleEnded = true;
                    java.util.List<Chapter.Chunk> rest = spoken(kts.chunks(new java.util.ArrayList<>(), true));   // whatever was held back
                    if (!rest.isEmpty()) ch.chunks.addAll(rest);
                    if (k == null || !k.kindleVisible()) main.post(() -> status("Kindle isn't on screen, so the page can't be turned. Open it to carry on.", false));
                } else {
                    kindleSig = p.signature;
                    kindleNext = p.nextStart;
                    // (with Kindle's continuous scrolling the new screen can start with the end of the last one again)
                    java.util.List<String> paras = KindleText.afterOverlap(kindleParas, p.paragraphs);
                    if (paras.size() != p.paragraphs.size() || (!paras.isEmpty() && !paras.get(0).equals(p.paragraphs.get(0))))
                        Log.i("LoudbookTest", "kindle: this screen starts with words already read, from: " + ends(paras.isEmpty() ? "" : paras.get(0)));
                    kindleParas = p.paragraphs;
                    java.util.List<Chapter.Chunk> got = kts.chunks(paras, false);
                    logKindle("turned", paras, got);
                    Chapter.Chunk bridge = kts.bridge(p.nextStart);
                    java.util.List<Chapter.Chunk> more = new java.util.ArrayList<>(spoken(got));
                    float frac = addBridge(more, bridge, kts);
                    int from = ch.size();
                    // the sentence that ran over the page break (being heard now) is partly on this page too
                    int pageFrom = splitIdx >= 0 && splitTurned && splitIdx == from - 1 ? splitIdx : from;
                    ch.chunks.addAll(more);
                    // (the page ended with its sentence: its first words may have been made already, see makeNextPageAhead)
                    Future<Voice.Clip> ah = aheadClip; String ak = aheadKey;
                    aheadClip = null; aheadKey = null;
                    if (ah != null) {
                        if (chapter == ch && !more.isEmpty() && ak != null && ak.equals(aheadFor(sid, speed, twoVoices(), Dialogue.openAt(ch, from), Dialogue.singles(ch, from), !Dialogue.singles(ch, from) && Dialogue.dashes(ch, from), more.get(0).say))) {
                            synchronized (clips) { if (!clips.containsKey(from)) clips.put(from, ah); }
                            Log.i("LoudbookTest", "kindle: the new page's first words were made ahead (" + (ah.isDone() ? "ready" : "still being made") + ")");
                        } else {
                            ah.cancel(false);
                            Log.i("LoudbookTest", "kindle: the new page doesn't start as expected; its first words made ahead aren't used");
                        }
                    }
                    // the page turned in the middle of a sentence: the player is still putting that sentence into the speaker
                    // (it gets to the next one only as it ends), so the new page's first sentences are made now, while it's
                    // heard. They used to be started only once it ended: the voice's whole time to make one, in silence
                    // (about 5 s with the PC's voice)
                    if (chapter == ch && !more.isEmpty()) {
                        Log.i("LoudbookTest", "kindle: making the new page's first sentences now (from " + from + ")");
                        for (int q = from; q < Math.min(ch.size(), from + 3); q++) clipFor(q);
                    }
                    kindleFrom = pageFrom; kindleTo = ch.size();
                    synchronized (splitLock) { splitTurned = false; splitIdx = frac >= 0 ? ch.size() - 1 : -1; splitFrac = frac; }
                    Log.i("LoudbookTest", "kindle page turned: +" + more.size() + " sentences");
                }
            } catch (Throwable t) { Log.w(TAG, "kindle page", t); if (kts == kt) kindleEnded = true; }   // (not the new reading's end)
            // (not after a new start: its own page turn may be the one running now)
            finally { if (kts == kt) { kindleQueued = true; kindleBusy = false; } }
            return null;
        });
    }

    // ---------------------------------------------------------------- Gemini (online voice)
    private final ExecutorService cloudPool = Executors.newSingleThreadExecutor();   // recording ahead: one request at a time
    // a request that reading is waiting for (a chapter just opened) doesn't queue behind a
    // recording-ahead request for another chapter, which can take minutes
    private final ExecutorService cloudNow = Executors.newSingleThreadExecutor();
    private final ExecutorService waiters = Executors.newCachedThreadPool();
    private volatile GeminiBook book;               // the playing chapter's recording
    private String bookKey = "";
    /** A request on its way, and what it covers: {book key, from, to} for each chapter in it. */
    private static final class Req { Future<?> f; final List<Object[]> covers = new ArrayList<>(); }
    private final List<Req> inflight = new ArrayList<>();
    volatile String cloudError = "";
    volatile long cloudRetryAt = 0;
    volatile String cloudStatus = "";

    /** Gemini is the voice (what it has recorded is played, even while a request can't be made). */
    boolean cloudOn() {
        return prefs.getBoolean("cloudOn", false) && !prefs.getString("cloudKey", "").trim().isEmpty();
    }
    /**
     * And a request can be made now (not waiting after a failed one, or until the free requests are
     * back). (This used to be cloudOn() too: one failed request turned Gemini off for a minute, so the
     * sentences it had recorded already were taken for the phone's voice, and any made meanwhile were
     * the phone's, gemini-test 2026-10-31)
     */
    boolean cloudAsk() { return cloudOn() && System.currentTimeMillis() >= cloudRetryAt; }
    void cloudChanged() { cloudRetryAt = 0; cloudError = ""; dropClips(); if (cloudOn()) asrReady(); if (playing && !paused) seek(pos); }
    private String cVoice() { return prefs.getString("cloudVoice", "Sulafat"); }
    private String cModel() { return prefs.getString("cloudModel", "gemini-3.8-flash-tts"); }
    private String cStyle() { return prefs.getString("cloudStyle", CloudVoice.DEFAULT_STYLE); }
    private File cloudRoot() { return new File(getCacheDir(), "gemini"); }

    private synchronized GeminiBook bookFor(Chapter ch) {
        String k = GeminiBook.key(ch.url, cVoice(), cModel(), cStyle());
        if (book == null || !k.equals(bookKey)) {
            book = GeminiBook.open(cloudRoot(), k); bookKey = k;
            // recorded before Gemini's read-out instructions were allowed for: time it again (free)
            for (GeminiBook.Made m : book.needsRetiming()) refineLater(ch, book, m);
        }
        book.bind(ch);
        return book;
    }

    /** Gemini requests made today (the free tier allows only a few). */
    int cloudRequestsToday() {
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
        return today.equals(prefs.getString("gemDay", "")) ? prefs.getInt("gemCount", 0) : 0;
    }
    private void countRequest() {
        String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
        prefs.edit().putString("gemDay", today).putInt("gemCount", cloudRequestsToday() + 1).apply();
    }


    private GeminiBook bookOf(Chapter c) {
        GeminiBook b = GeminiBook.open(cloudRoot(), GeminiBook.key(c.url, cVoice(), cModel(), cStyle()));
        b.bind(c);
        return b;
    }

    /**
     * The request that will record sentence i: the one already on its way if it covers i, or a new
     * one from i, packed as full as a request can be (on into the next chapter).
     */
    private synchronized Future<?> recording(Chapter ch, GeminiBook b, int i) {
        String k = GeminiBook.key(ch.url, cVoice(), cModel(), cStyle());
        inflight.removeIf(r -> r.f.isDone());
        for (Req r : inflight) for (Object[] c : r.covers) if (k.equals(c[0]) && i >= (int) c[1] && i < (int) c[2]) return r.f;
        for (Req r : inflight) for (Object[] c : r.covers) if (k.equals(c[0]) && i > (int) c[1] && i - (int) c[2] < 40) return r.f;   // wait: it may run on far enough
        // just before one on its way (it was started a little ahead, while the phone's voice reads up to it)
        for (Req r : inflight) for (Object[] c : r.covers) if (k.equals(c[0]) && i < (int) c[1] && (int) c[1] - i < 80) return r.f;
        if (!cloudAsk()) {
            // (no request now, after one failed or with the day's used up: the phone's voice reads it)
            java.util.concurrent.FutureTask<Object> no = new java.util.concurrent.FutureTask<>(() -> { throw new IOException("Gemini can't be asked again yet"); });
            no.run();
            return no;
        }
        return request(ch, b, i, true, true);
    }

    /** Whether sentence i of ch comes before where the request on its way for ch starts (so Gemini won't have it soon). */
    private synchronized boolean beforeRequest(Chapter ch, int i) {
        String k = GeminiBook.key(ch.url, cVoice(), cModel(), cStyle());
        for (Req r : inflight) if (!r.f.isDone()) for (Object[] c : r.covers) if (k.equals(c[0]) && i < (int) c[1]) return true;
        return false;
    }

    /** Whether a request on its way covers sentence i of ch. */
    private synchronized boolean covered(Chapter ch, int i) {
        String k = GeminiBook.key(ch.url, cVoice(), cModel(), cStyle());
        inflight.removeIf(r -> r.f.isDone());
        for (Req r : inflight) for (Object[] c : r.covers) if (k.equals(c[0]) && i >= (int) c[1] && i < (int) c[2]) return true;
        return false;
    }

    private synchronized boolean requesting() { inflight.removeIf(r -> r.f.isDone()); return !inflight.isEmpty(); }

    /** Starts a request from sentence i of a chapter. now: reading is waiting for it (it goes ahead of recording ahead). */
    private synchronized Future<?> request(Chapter ch, GeminiBook b, int i, boolean follow, boolean now) {
        inflight.removeIf(r -> r.f.isDone());
        int at = pos;
        // (from where reading is, not from i: the sentences ahead are waited for all at once, and when sentence 2's waiter got
        // here first the request started at 2, and sentences 0-1 waited for all of it, then the phone's voice read them: a minute
        // of silence at the start, gemini-test 2026-10-30. With the phone's voice filling in, leadFrom says where Gemini takes over)
        if (now && ch == chapter && i >= at && i - at <= READ_AHEAD && b.nextHave(at, ch.size()) > i) i = leadFrom(ch, b, at);
        else if (now && ch == chapter && i > at && i - at <= READ_AHEAD + 2) {
            // (from the first sentence not recorded yet after where reading is, not from the waiter
            // that got here first: sentence 9's waiter asked from 9 while 7 and 8 were missing too,
            // so the phone's voice read them, then a request just for them followed. gemini-test 2026-10-31)
            int m = b.nextMissing(at, i);
            // (not one the phone's voice is reading already, or one an earlier request holds)
            while (m < i && (covered(ch, m) || phoneRead.contains(m))) m = b.nextMissing(m + 1, i);
            if (m < i) i = m;
        }
        List<GeminiBook.Span> plan = plan(ch, b, i, sizeFor(ch, b, i));
        Req r = new Req();
        for (GeminiBook.Span sp : plan) r.covers.add(new Object[]{GeminiBook.key(sp.ch.url, cVoice(), cModel(), cStyle()), sp.from, sp.to});
        r.f = (now && !inflight.isEmpty() ? cloudNow : cloudPool).submit(() -> { record(plan, follow); return null; });
        inflight.add(r);
        return r.f;
    }
    private Future<?> request(Chapter ch, GeminiBook b, int i, boolean follow) { return request(ch, b, i, follow, false); }

    /** Letters a request can hold (Google stops longer ones early): learned from the recordings. */
    private int capChars() { return prefs.getInt("gemCapChars", 24000); }

    /**
     * What one request covers, from sentence i: the rest of this chapter (up to what's recorded
     * already, or what a request can hold), and if there's room left, on into the next chapters
     * whose text is already loaded, so no part of a request goes to waste.
     */
    private List<GeminiBook.Span> plan(Chapter ch, GeminiBook b, int i, int cap) {
        List<GeminiBook.Span> out = new ArrayList<>();
        int used = 0;
        Chapter c = ch; GeminiBook cb = b; int f = i;
        for (int hops = 0; hops < 5 && c != null; hops++) {
            int end = cb.nextHave(f, c.size()), t = f;
            while (t < end && (out.isEmpty() && t == f || used + c.chunks.get(t).say.length() <= cap)) { used += c.chunks.get(t).say.length() + 1; t++; }
            // (not a sentence or two left over before the end, or before what's recorded already: that would be a
            // request of its own, with its wait and one of today's requests, for a few seconds of audio.
            // "Then even that was gone." alone after 7-15, gemini-test 2026-10-31)
            if (t > f && t < end) {
                int rest = 0;
                for (int q = t; q < end; q++) rest += c.chunks.get(q).say.length() + 1;
                // (two sentences, 181 letters, after a 900-letter request all at once were still left over:
                // the limit was a sixth of that, gemini-test 2026-10-31. Now a quarter, or any two sentences
                // that aren't long)
                if (rest <= Math.max(250, Math.min(500, cap / 4)) || end - t <= 2 && rest <= 600) { used += rest; t = end; }
            }
            if (t > f) out.add(new GeminiBook.Span(c, cb, f, t));
            if (t < c.size() || used >= cap * 0.95 || !autoNext) break;   // stopped inside this chapter
            // room left: on into the next chapter, if its text is here already
            Chapter nx = loadedNext(c);
            if (nx == null || "kindle".equals(nx.site)) break;
            GeminiBook nb = bookOf(nx);
            c = nx; cb = nb; f = nb.nextMissing(0, nx.size());      // (its start may be recorded already, packed into an earlier request)
        }
        if (out.isEmpty()) out.add(new GeminiBook.Span(ch, b, i, Math.min(ch.size(), i + 1)));
        return out;
    }

    /** The chapter after c, if its text has been loaded already (no waiting for it). */
    private Chapter loadedNext(Chapter c) {
        if (c == null || c.nextUrl == null) return null;
        if (c.nextUrl.equals(nextFor) && nextCh != null) return nextCh;
        final Chapter[] got = new Chapter[1];
        Runnable look = () -> { try { got[0] = fetcher().ready(c.nextUrl); } catch (Throwable ignored) { } };
        if (Looper.myLooper() == Looper.getMainLooper()) look.run();
        else {
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            main.post(() -> { look.run(); done.countDown(); });
            try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
        }
        return got[0];
    }

    /** One request for the planned sentences. If Google stops early, the rest of this chapter follows straight away. */
    private void record(List<GeminiBook.Span> plan, boolean follow) throws Exception {
        GeminiBook.Span first = plan.get(0);
        Chapter ch = first.ch; GeminiBook b = first.book;
        int from = first.from, to = first.to;
        if (b.has(from)) return;
        // (how long the wait for its first sound should be, from how Google has been doing: streamed, its usual wait; whole,
        //  the recording's length at Google's speed on top. A wait of half a minute or more with nothing said looked stuck)
        int letters = 0;
        for (GeminiBook.Span sp : plan) for (int k = sp.from; k < sp.to && k < sp.ch.size(); k++) letters += sp.ch.chunks.get(k).say.length() + 1;
        long expect = Math.round(gemLatency() + (streamToday() ? 0 : letters * gemPace() / Math.max(0.3, gemRate())));
        cloudStatus = "Gemini is recording " + (from == 0 ? "the chapter" : "the rest of the chapter") + (plan.size() > 1 ? " and the start of the next" : "") + " (one request)"
            + (expect >= 10 ? ", about " + (expect < 60 ? (expect + 4) / 5 * 5 + " s" : (expect + 30) / 60 + " min") : "") + "\u2026";
        if (ch == chapter) main.post(() -> status(cloudStatus, false));
        long t0 = System.currentTimeMillis();
        int got;
        GeminiBook.Made made;
        try {
            countRequest();
            double[] pace = new double[1];
            // streamed and listened to as it arrives (reading starts in seconds), when the
            // recogniser is ready; otherwise the whole recording first, timed afterwards
            String today = new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date());
            boolean stream = streamToday();
            AsrAligner live = asrSoon();
            trail("asked Google for sentences " + from + "-" + (to - 1) + (plan.size() > 1 ? " and the next chapter's start" : "")
                + (stream ? ", streamed" : ", all at once") + (live == null ? " (no recogniser)" : ""));
            Log.i("LoudbookTest", "gemini: asking Google for sentences " + from + "-" + (to - 1) + (plan.size() > 1 ? " and the next chapter's start" : "")
                + (ch == chapter && playAt > 0 ? ", " + (System.currentTimeMillis() - playAt) + " ms after play" : "") + (live == null ? " (no recogniser: not streamed)" : ""));
            made = b.fetch(ch, from, to, prefs.getString("cloudKey", ""), cModel(), cVoice(), cStyle(),
                prefs.getFloat("gemPace:" + cVoice(), 0f), pace, live, new ArrayList<>(plan.subList(1, plan.size())), stream);
            got = made.count;
            prefs.edit().putString("gemHow", CloudVoice.how + (made.timed ? "; timed by the words as it arrived" : "")
                + (CloudVoice.howProblem.isEmpty() ? "" : " (first try: " + CloudVoice.howProblem + ")")).apply();
            Log.i("LoudbookTest", "gemini: " + got + " of " + (to - from) + " sentences" + (plan.size() > 1 ? " + " + made.extra + " of the next chapter's" : "")
                + ", " + made.chars + " letters, " + Math.round(made.seconds) + " s, " + CloudVoice.how + (made.timed ? ", timed live" : "")
                + ", ready after " + (System.currentTimeMillis() - t0) / 1000 + " s");
            // a stream that stops early (Google sometimes cuts streamed speech off after a minute)
            // would cost a request per minute: ask for whole recordings for the rest of the day
            // (one sentence left out at the very end isn't Google stopping early: the next request
            // starts with it. Counting it as stopping early shrank every request to the smallest
            // size, stopped streaming for the day, and asked again for that one sentence)
            int missing = made.asked - made.count - made.extra;
            boolean short_ = missing >= 2;
            boolean cutOff = made.streamed && short_ && !made.broke && made.seconds < 150;
            // (streamed, but the audio came all at once at the end: no gain from streaming, and streamed requests are the
            //  biggest, so the wait was the whole recording's: smaller whole recordings for the rest of today)
            boolean burst = !cutOff && GeminiBook.burst(made);
            if (burst) {
                made.note = (made.note.isEmpty() ? "" : made.note + "; ") + "streamed, but the audio came all at once at the end";
                Log.i("LoudbookTest", "gemini: the stream's audio came all at once (first audio " + made.firstAudioMs / 1000 + " s, all in " + made.totalMs / 1000 + " s): whole recordings for today");
            }
            if (cutOff || burst) prefs.edit().putString("gemNoStream", today).apply();
            // how much a request can hold: when Google stops one early, that's the most (a little
            // less, to be safe); when a long one comes back whole, it can hold at least that much
            else if (short_ && !made.broke && made.chars > 3000) prefs.edit().putInt("gemCapChars", Math.max(4000, made.chars * 95 / 100)).apply();
            else if (!short_ && made.chars > capChars() * 0.85) prefs.edit().putInt("gemCapChars", Math.min(60000, made.chars * 115 / 100)).apply();
            // (a stream that came as a stream: from now on today, streamed requests are as big as Google allows (sizeFor). Its
            //  own step: put in the chain above, it kept the size from growing)
            if (!cutOff && !burst && made.streamed && !short_ && !made.broke) prefs.edit().putString("gemStreamOk", today).apply();
            if (pace[0] > 0) prefs.edit().putFloat("gemPace:" + cVoice(), (float) pace[0]).apply();
            learnSpeed(made, short_);
            noteTiming(made, short_, cutOff || burst);
            trail("Google's recording: sentences " + from + "-" + (from + made.count - 1) + (made.extra > 0 ? " + " + made.extra + " of the next chapter" : "")
                + (missing > 0 ? ", " + missing + " left out" : "") + (made.note.isEmpty() ? "" : " (" + made.note + ")"));
            cloudError = "";
        } catch (CloudVoice.Limited ex) {
            // Google says when requests are available again: wait exactly that long
            cloudRetryAt = System.currentTimeMillis() + ex.retryMs;
            prefs.edit().putLong("gemRetryAt", cloudRetryAt).apply();
            cloudError = ex.getMessage();
            String when = android.text.format.DateFormat.getTimeFormat(this).format(new java.util.Date(cloudRetryAt));
            main.post(() -> status("Gemini's free requests are used up until " + when + ". The regular voice reads until then.", false));
            throw ex;
        } catch (Exception ex) {
            cloudError = String.valueOf(ex.getMessage());
            cloudRetryAt = System.currentTimeMillis() + 60_000;
            // (said nowhere before: a request that failed left only the phone's voice to show for it)
            Log.i("LoudbookTest", "gemini: the request for sentences " + from + "-" + (to - 1) + " failed: " + cloudError + "; no request for a minute");
            trail("Google's recording of sentences " + from + "-" + (to - 1) + " failed: " + cloudError);
            main.post(() -> status("Gemini: " + cloudError + ". Another voice reads for now.", false));
            throw ex;
        }
        if (KindleService.testBuild())
            for (int k = from; k < from + got; k++) Log.i("LoudbookTest", "gemini cut " + k + ": " + Math.round(b.startOf(k) * 1000.0 / 24000) / 1000.0
                + " " + b.secondsOf(k) + " | " + ch.chunks.get(k).say);
        if (!made.timed) refineLater(ch, b, made);
        workSecs += (System.currentTimeMillis() - t0) / 1000.0;
        GeminiBook.trim(cloudRoot(), 800L << 20);
        if (ch == chapter) main.post(() -> status("", false));
        // Google stopped early: ask for the rest now, so it's ready when it's needed (one sentence
        // left out at the end isn't worth a request of its own: reading ahead packs it into the next)
        if (follow && from + got < to - 1 && chapter == ch) {
            final int next = from + got;
            waiters.submit(() -> { request(ch, b, next, true); return null; });
        }
    }

    private String today() { return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()); }

    /** Whether today's requests are streamed (Google sends the audio as it's made; reading starts within seconds). */
    private boolean streamToday() { return !today().equals(prefs.getString("gemNoStream", "")) && prefs.getBoolean("gemExact", true); }

    /** Google's wait before audio comes (s), and how fast it makes a whole recording (seconds of audio a second), learned from requests. */
    private double gemLatency() { return prefs.getFloat("gemLat", 6f); }

    /**
     * Whether the next request will be streamed. record() fetches the recogniser first if it isn't
     * loaded yet (asrNow), so that's only a short wait, not a whole recording: guessing "all at once"
     * here made the first request of a fresh install start near the end of the chapter.
     */
    private boolean willStream() { return streamToday() && (asr.loaded() || asrFetching || AsrAligner.downloaded(new File(getFilesDir(), "asr"))); }
    private double gemRate() { return prefs.getFloat("gemRate", 1.5f); }
    private double gemPace() { float p = prefs.getFloat("gemPace:" + cVoice(), 0f); return p > 0.02 && p < 0.2 ? p : 0.065; }

    private void learnSpeed(GeminiBook.Made m, boolean short_) {
        if (m.firstAudioMs <= 0 || m.seconds < 5) return;
        SharedPreferences.Editor e = prefs.edit();
        double first = m.firstAudioMs / 1000.0;
        // (a stream that came all at once is learned from as a whole recording: its first audio is the whole wait)
        if (m.streamed && !GeminiBook.burst(m)) e.putFloat("gemLat", (float) (0.6 * gemLatency() + 0.4 * Math.min(60, first)));
        else {
            // all at once: the audio comes once the whole recording is made
            double r = m.seconds / Math.max(1, first - Math.min(gemLatency(), first * 0.5));
            e.putFloat("gemRate", (float) Math.max(0.3, Math.min(20, 0.5 * gemRate() + 0.5 * r)));
        }
        e.apply();
    }

    /** One line per request, newest first, for Settings ("Gemini timing"): what took how long. */
    private void noteTiming(GeminiBook.Made m, boolean short_, boolean noStream) {
        String when = new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date());
        String line = when + "  " + m.chars + " letters, " + mmss(m.seconds) + " of audio (" + (m.count + m.extra) + " of " + m.asked + " sentences), "
            + (m.streamed ? "streamed" : "all at once") + ": first audio after " + (m.firstAudioMs < 0 ? "-" : secs(m.firstAudioMs))
            + ", first sentence ready " + secs(m.firstReadyMs) + ", all in after " + mmss(m.totalMs / 1000.0)
            + (m.asrWaitMs > 500 ? ", the listener ready after " + secs(m.asrWaitMs) + " (fetched or loaded meanwhile)" : "")
            + (short_ ? "; Google stopped early" : m.count + m.extra < m.asked ? "; the last sentence was left out (the next request starts with it)" : "")
            + (noStream ? " (so whole recordings for the rest of today)" : "") + (m.note.isEmpty() ? "" : "\n      (" + m.note + ")");
        Log.i("LoudbookTest", "gemini timing: " + line);
        String old = prefs.getString("gemTimes", "");
        String[] ls = old.isEmpty() ? new String[0] : old.split("\n");
        StringBuilder sb = new StringBuilder(line);
        for (int k = 0; k < Math.min(11, ls.length); k++) sb.append('\n').append(ls[k]);
        prefs.edit().putString("gemTimes", sb.toString()).apply();
    }
    private static String secs(long ms) { return String.format(java.util.Locale.US, "%.1f s", ms / 1000.0); }
    private static String mmss(double s) { long t = Math.round(s); return t < 60 ? t + " s" : (t / 60) + ":" + String.format(java.util.Locale.US, "%02d", t % 60); }

    /** Seconds of recording ready from where reading is up to sentence i of ch (ch: this chapter or the next). */
    private double readyAhead(Chapter ch, GeminiBook b, int i) {
        Chapter cur = chapter;
        if (cur == null) return 0;
        double s = 0;
        if (ch == cur) { for (int k = pos; k < i; k++) s += b.secondsOf(k); return s; }
        GeminiBook cb = book;
        if (cb != null) for (int k = pos; k < cur.size(); k++) s += cb.secondsOf(k);
        for (int k = 0; k < i; k++) s += b.secondsOf(k);
        return s;
    }

    /**
     * How many letters a request from sentence i should ask for. Streamed: as many as Google
     * allows (the audio comes as it's made). All at once: only as much as Google can make before
     * the recording already there runs out, so reading never stops to wait (the first request,
     * with nothing ahead, about a minute's worth); each one after can be bigger.
     */
    private int sizeFor(Chapter ch, GeminiBook b, int i) {
        int cap = capChars();
        // (streamed as big as Google allows only once a stream has come as a stream today: the day's first is sized like a
        //  whole recording, as Google sometimes sends a "stream" all at once at the end, and the wait was then the whole
        //  chapter's, about a minute. One more request a day at most)
        if (willStream() && today().equals(prefs.getString("gemStreamOk", ""))) return cap;
        double ahead = readyAhead(ch, b, i);
        // (the first: smaller when nothing else reads meanwhile, so Gemini's voice comes sooner)
        boolean fill = prefs.getBoolean("gemFill", false);
        double secs = Math.max(ahead < 1 ? (fill ? FIRST_SECS : 45) : fill ? 120 : 60, (ahead - gemLatency() - 10) * gemRate());
        return (int) Math.max(900, Math.min(cap, secs / gemPace()));
    }

    /**
     * Reading starts with nothing recorded: the phone's voice reads while Google makes the first of
     * the recording, so the request starts where the phone's voice will have got to by then (not
     * at the first sentence, which would be read twice over, and the recording of it wasted).
     */
    private int leadFrom(Chapter ch, GeminiBook b, int i) {
        if (!prefs.getBoolean("gemFill", false) || !voice.ready()) return i;
        boolean streamed = streamToday();              // (record() streams whenever today allows; it fetches the recogniser first if need be)
        double wait = gemLatency() + (streamed ? (asr.loaded() ? 3 : 8) : FIRST_SECS / gemRate());
        double phonePace = 0.068 / Math.max(0.5, speed);                 // (the phone's voice: seconds a letter)
        double t = 0;
        int k = i;
        while (k < ch.size() - 1 && t < wait && !b.has(k)) { t += Math.max(1, ch.chunks.get(k).say.length()) * phonePace + 0.3; k++; }
        // (from the start of a paragraph if one starts near there, so Gemini takes over at a natural place)
        for (int q = k; q < Math.min(ch.size(), k + 4); q++) if (q > 0 && ch.chunks.get(q).block != ch.chunks.get(q - 1).block) { k = q; break; }
        // (a short chapter: not past its middle, so the request isn't a sentence or two at its very end)
        k = Math.min(k, i + (ch.size() - i) / 2);
        if (k > i) Log.i("LoudbookTest", "gemini: starting from sentence " + k + " (about " + Math.round(wait) + " s ahead); the phone's voice reads up to it");
        return k;
    }
    /** All at once (not streamed), the first request at a start: about this many seconds of audio. */
    private static final double FIRST_SECS = 150;

    /** How much recording to keep ready ahead of reading: when less is left, the next request starts. */
    private double aheadWanted() {
        if (willStream()) return 180;
        return Math.min(1800, gemLatency() + capChars() * gemPace() / gemRate() + 60);
    }

    /**
     * Records ahead while reading: when less than a few minutes of recording is left ahead of
     * where reading is (in this chapter and on into the next), the next request starts, packed
     * full from the first sentence not yet recorded. So there's no wait, at a page turn or a
     * chapter turn.
     */
    private void recordAhead(Chapter ch, int here) {
        if (!cloudAsk() || !prefs.getBoolean("gemPrefetch", true) || "kindle".equals(ch.site) || "text".equals(ch.site)) return;
        if (requesting()) return;
        GeminiBook b = bookFor(ch);
        double ahead = 0;
        int k = here;
        // (the phone's voice is reading up to where Gemini's recording starts: count from there, or
        // this asks again for the part the phone's voice is reading)
        int nh = b.nextHave(here, ch.size());
        if (!b.has(here) && nh < ch.size() && !prefs.getBoolean("gemBackfill", false)) k = nh;
        for (; k < ch.size() && b.has(k); k++) ahead += b.secondsOf(k);
        // (a gap of a sentence or two inside the recording is read by the phone's voice, as clipFor
        // does: not a request of its own. The recording goes on after it)
        for (int hop = 0; hop < 4 && k < ch.size() && k > b.firstHave(ch.size()); hop++) {
            int after = b.nextHave(k, ch.size());
            if (after >= ch.size() || after - k > 3) break;
            for (int q = k; q < after; q++) ahead += ch.chunks.get(q).say.length() * 0.068;
            for (k = after; k < ch.size() && b.has(k); k++) ahead += b.secondsOf(k);
        }
        Chapter c = ch; GeminiBook cb = b; int miss = k;
        if (k >= ch.size()) {
            if (!autoNext) return;
            Chapter nx = loadedNext(ch);
            if (nx == null) return;
            GeminiBook nb = bookOf(nx);
            int j = 0;
            for (; j < nx.size() && nb.has(j); j++) ahead += nb.secondsOf(j);
            if (j >= nx.size()) return;                               // (all of the next one is recorded too)
            c = nx; cb = nb; miss = j;
        }
        if (ahead > aheadWanted()) return;
        Log.i("LoudbookTest", "gemini: " + Math.round(ahead) + " s recorded ahead, recording on from " + (c == ch ? "sentence " + miss : "the next chapter's sentence " + miss));
        request(c, cb, miss, c == ch);
    }
    private int aheadAsked = -1;

    // exact sentence timing: a recogniser listens to each new recording once, on its own thread
    private final ExecutorService asrThread = Executors.newSingleThreadExecutor();
    private final AsrAligner asr = new AsrAligner();
    private volatile boolean asrFetching;

    /** The recogniser, if exact timing is on and it's on the phone (it's fetched in the background otherwise). */
    private AsrAligner asrReady() {
        if (!prefs.getBoolean("gemExact", true)) return null;
        File d = new File(getFilesDir(), "asr");
        if (AsrAligner.downloaded(d)) {
            try { asr.load(d); return asr; } catch (Throwable t) { Log.w(TAG, "recogniser", t); return null; }
        }
        if (!asrFetching) {
            asrFetching = true;
            asrThread.submit(() -> { try { AsrAligner.fetch(d, null); } catch (Throwable t) { Log.w(TAG, "recogniser download", t); } asrFetching = false; return null; });
        }
        return null;
    }

    /**
     * The recogniser for a request about to go: fetched now if it isn't on the phone yet (20 MB,
     * once). Without it a recording can't be streamed, and is timed by its pauses only, which on a
     * long chapter can lose its place (sentences out of step with the voice).
     */
    private AsrAligner asrNow() {
        AsrAligner a = asrReady();
        if (a != null || !prefs.getBoolean("gemExact", true)) return a;
        File d = new File(getFilesDir(), "asr");
        try {
            // (asrReady started fetching it in the background: wait for that, a minute and a half at most)
            for (int k = 0; k < 900 && asrFetching && !AsrAligner.downloaded(d); k++) Thread.sleep(100);
            if (!AsrAligner.downloaded(d)) return null;
            asr.load(d);
            return asr;
        } catch (Throwable t) { Log.w(TAG, "recogniser", t); return null; }
    }

    /**
     * The recogniser for a request about to go, without waiting for it to load if it's on the phone
     * already: it loads (on its own thread) while Google makes the start of the recording, and
     * listens from the start once it's ready. (asrNow waited first: 7 s before the first request.)
     */
    private AsrAligner asrSoon() {
        if (asr.loaded() || !prefs.getBoolean("gemExact", true)) return asrNow();
        File d = new File(getFilesDir(), "asr");
        if (asr.loading) return asr;
        // (not on the phone yet: it's fetched (20 MB, once) and loaded while Google makes the recording.
        // The first request on a new phone waited for both: 11 s after play, gemini-test 2026-10-31)
        if (!AsrAligner.downloaded(d)) asrReady();                      // (starts fetching it, if it isn't already)
        asr.loading = true;
        asrThread.submit(() -> {                                        // (after the fetch: one thread)
            try { if (!AsrAligner.downloaded(d)) for (int k = 0; k < 900 && asrFetching; k++) Thread.sleep(100); asrReady(); }
            finally { if (!asr.loaded()) asr.loading = false; }
            return null;
        });
        return asr;
    }

    private void refineLater(Chapter ch, GeminiBook b, GeminiBook.Made m) {
        if (!prefs.getBoolean("gemExact", true)) return;
        asrThread.submit(() -> {
            try {
                File d = new File(getFilesDir(), "asr");
                if (!AsrAligner.downloaded(d)) AsrAligner.fetch(d, null);
                asr.load(d);
                long t0 = System.currentTimeMillis();
                b.refine(ch, m, asr);
                Log.i(TAG, "sentence timing: " + b.lastRefined + " cuts moved, " + (System.currentTimeMillis() - t0) + " ms");
            } catch (Throwable t) { Log.w(TAG, "sentence timing", t); }
            return null;
        });
    }

    /** The next chapter's text, loaded by the screen near the end of this one: record ahead into it. */
    void cloudPrefetch(Chapter n) {
        Chapter ch = chapter;
        if (!cloudAsk() || n == null || ch == null || !n.url.equals(ch.nextUrl)) return;
        if (nextCh == null) { nextFor = n.url; nextCh = n; }
        final int here = pos;
        waiters.submit(() -> { recordAhead(ch, here); return null; });
    }
    private String prefetchAsked = "";

    private volatile Voice.Clip current;

    // the phone's voice reading while Gemini gets ready
    private volatile boolean filling;
    private final Map<Integer, Future<Voice.Clip>> fills = new HashMap<>();
    private volatile long playAt;
    private volatile int firstSoundFor = -1;

    private boolean geminiReads(Chapter ch) { return cloudOn() && !"kindle".equals(ch.site) && !"text".equals(ch.site); }

    /** The phone's voice for sentence i (made once, a little ahead). */
    private Future<Voice.Clip> fillFor(Chapter ch, int i) {
        if (i < 0 || i >= ch.size()) return null;
        synchronized (clips) {
            Future<Voice.Clip> f = fills.get(i);
            if (f != null) return f;
            final int want = sid; final float sp = speed; final String text = ch.chunks.get(i).say;
            f = synth.submit(() -> learned(makeVoiced(ch, i, text, want, sp), want));
            fills.put(i, f);
            return f;
        }
    }

    private void logFirstSound(int myGen, boolean gem, boolean byPhone) {
        firstSoundFor = myGen;
        long ms = System.currentTimeMillis() - playAt;
        // (the first start of this chapter, for "Which voice?": how long it took to start, and from what)
        if (chapterFirstFor < 0) {
            chapterFirstFor = myGen;
            Chapter c0 = chapter;
            chapterStart = "started " + secs(ms) + " after play" + (c0 != null && c0 == turnedTo ? " (it went on from the chapter before)" : "")
                + ", at " + new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date());
            trail("chapter " + chapterStart);
        }
        String how = !gem ? "" : byPhone ? " (the phone's voice, while Gemini got ready)" : " (Gemini)";
        Log.i("LoudbookTest", "start: first sound after " + ms + " ms" + how);
        if (gem) prefs.edit().putString("gemStart", new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(new java.util.Date())
            + "  pressed play: first sound after " + secs(ms) + how).apply();
    }

    /**
     * Plays Gemini's recording from sentence start as it streams in, straight from the file it's
     * saved to: Gemini's voice from its first word, rather than waiting until the first sentence
     * can be told apart (or the phone's voice reading meanwhile). Each sentence's highlight goes in
     * at its place in the audio as soon as the recogniser has found where it starts, so it moves
     * when the voice gets there; a sentence not found yet just isn't highlighted until it is.
     * Stops at the end of this chapter's part of the recording (or where Google stopped).
     * Returns the first sentence it didn't play, or -1 if interrupted.
     */
    private int playLive(GeminiBook b, GeminiBook.Live lv, int start, Chapter ch, int myGen, java.util.ArrayDeque<long[]> marks) {
        final int rate = 24000;
        AudioTrack t = ensureTrack(rate);
        Voice.Clip live = new Voice.Clip(new float[0], rate, 1f, 0);
        applyRate(t, live);
        current = live;                  // (a speed change now: worked out against the phone voice's clip before it)
        long at = b.partOf(start) == lv.part ? Math.max(0, b.startOf(start)) : 0;
        if (offsetIdx == start && b.partOf(start) == lv.part) { at += Math.max(0, offsetSamples); }
        offsetIdx = -1;
        clipOffset.put(start, b.partOf(start) == lv.part ? at - Math.max(0, b.startOf(start)) : 0L);
        srcOf.put(start, "Gemini as it arrives, " + (b.has(start) ? b.describe(start) : "from the start of its recording (not told apart yet)"));
        trail("Gemini plays as it arrives, from sentence " + start + String.format(java.util.Locale.US, " (%.1f s into its recording; %.1f s in so far)", at / 24000.0, lv.bytes / 2 / 24000.0));
        final long base = framesWritten - at;                    // (track frame of the recording's sample 0)
        marks.add(new long[]{framesWritten, start, 0});
        int nextMark = start + 1, marked = start + 1;    // (filed up to; highlights put in up to)
        long endAt = -1;
        boolean starved = false;
        Log.i("LoudbookTest", "gemini: playing as it arrives, from sentence " + start + " (" + lv.bytes / 2 / rate + " s in so far)");
        while (gen == myGen) {
            if (paused) { sleep(40); continue; }
            // (the sleep timer: the loop's check pauses; it only ran at the end of the part, minutes of 5% volume later)
            if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) return nextMark;
            // sentences found since: each one's highlight goes in where it starts
            while (nextMark < lv.to && b.has(nextMark) && b.partOf(nextMark) == lv.part) {
                long s = b.startOf(nextMark);
                long len = Math.max(0, b.endOf(nextMark) - s);
                String late = lateBy(t, base + s, rate);
                if (nextMark >= marked) marks.add(new long[]{base + s, nextMark, len});
                srcOf.put(nextMark, "Gemini as it arrives, " + b.describe(nextMark) + (nextMark >= marked ? late : marked > nextMark ? " (highlighted when its start was heard)" : ""));
                Log.i("LoudbookTest", "clip " + nextMark + ": " + Math.round(len * 100.0 / rate) / 100.0 + " s, gemini (as it arrives)");
                nextMark++;
                marked = Math.max(marked, nextMark);
            }
            // (and the one after the last filed: it's filed only once the sentence after it is heard, but
            // where it starts is known already, where the one before it ends. Waiting for it to be filed
            // left the title highlighted 5 s into the first sentence, gemini-test 2026-10-31; with Google
            // sending no faster than it's heard, every highlight would come a whole sentence late)
            if (marked == nextMark && nextMark < lv.to && nextMark - 1 >= start && b.has(nextMark - 1) && b.partOf(nextMark - 1) == lv.part) {
                long s = b.endOf(nextMark - 1);
                long len = (long) (Math.max(1, ch.chunks.get(nextMark).say.length()) * gemPace() * rate);
                marks.add(new long[]{base + s, nextMark, len});
                srcOf.put(nextMark, "Gemini as it arrives, its start heard at " + String.format(java.util.Locale.US, "%.1f s", s / (double) rate) + lateBy(t, base + s, rate));
                marked = nextMark + 1;
            }
            if (nextMark >= lv.to) endAt = b.endOf(lv.to - 1);                // (the end of this chapter's part)
            boolean done = lv.done;
            long have = lv.bytes / 2;
            long upTo;
            if (endAt >= 0) upTo = Math.min(have, endAt);
            else if (done) upTo = nextMark - 1 >= start && b.partOf(nextMark - 1) == lv.part ? b.endOf(nextMark - 1) : have;
            else upTo = have - rate / 2;                              // (half a second behind what's in: Google sends it in pieces)
            if (at < upTo) {
                int n = (int) Math.min(rate / 5, upTo - at);
                float[] x;
                try { x = new CloudVoice.Pcm(lv.f, 0, have * 2, rate).read(at, n); }
                catch (IOException e) { Log.w(TAG, "gemini live", e); return nextMark; }
                if (x.length == 0) { sleep(30); continue; }
                if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) t.play();
                if (firstSoundFor != myGen) logFirstSound(myGen, true, false);
                int off = 0;
                while (off < x.length && gen == myGen) {
                    if (paused) { sleep(40); continue; }
                    int w = t.write(x, off, Math.min(2048, x.length - off), AudioTrack.WRITE_BLOCKING);
                    if (w < 0) { audioFailed(w, myGen); return -1; }
                    off += w; if (gen == myGen) framesWritten += w; at += w; starved = false;
                    heard(ch, marks, myGen);
                }
                continue;
            }
            if (done || (endAt >= 0 && at >= endAt)) break;
            if (!starved && queuedSecs() < 0.05 && at > 0) { starved = true; Log.i("LoudbookTest", "gemini: waiting for Google's audio (" + at / rate + " s played)"); }
            heard(ch, marks, myGen);
            sleep(30);
        }
        if (gen != myGen) return -1;
        // (a highlight put in for a sentence that wasn't filed in the end (Google stopped in it): not this one's to show)
        final int stop = nextMark;
        if (marked > stop) marks.removeIf(m -> m[1] >= stop);
        Log.i("LoudbookTest", "gemini: played as it arrived up to sentence " + (nextMark - 1));
        return nextMark;
    }

    /** " (found 1.2 s after the voice got there)" if the speaker has gone past track frame f already, else "". */
    private static String lateBy(AudioTrack t, long f, int rate) {
        long head = t.getPlaybackHeadPosition() & 0xffffffffL;
        return head > f ? String.format(java.util.Locale.US, " (found %.1f s after the voice got there)", (head - f) / (double) rate) : "";
    }

    /** Seconds of audio queued in the track and not heard yet. */
    private double queuedSecs() {
        AudioTrack t = track;
        if (t == null) return 0;
        long head = t.getPlaybackHeadPosition() & 0xffffffffL;
        return Math.max(0, framesWritten - head) / (double) Math.max(1, t.getSampleRate());
    }

    /**
     * The player thread. Sentences are streamed into the AudioTrack back to back, with no waiting
     * for one to finish before the next goes in: that is what keeps paragraphs flowing without a
     * gap. Which sentence is being heard is worked out from the track's playback position.
     */
    private volatile Thread prevPlayer;
    /** The player stopped last (a seek, a new chapter): it may be inside a blocking write, which finishes into the flushed
     *  track after stopPlayback (up to 2048 frames of the old sentence heard first). Wait for it, then flush that out. */
    private void afterPrevPlayer(int myGen) {
        Thread pp = prevPlayer;
        if (pp == null || pp == Thread.currentThread()) return;
        try { pp.join(300); } catch (InterruptedException e) { return; }
        if (pp.isAlive()) return;
        if (prevPlayer == pp) prevPlayer = null;
        AudioTrack t = track;
        if (t != null && gen == myGen && framesWritten == 0) { try { t.pause(); t.flush(); } catch (Exception ignored) { } }
    }

    private void loop(int myGen) {
        java.util.ArrayDeque<long[]> marks = new java.util.ArrayDeque<>();   // {first frame, sentence}
        afterPrevPlayer(myGen);
        try {
            final Chapter ch = chapter;
            if (ch == null) return;
            int next = pos;
            int failAt = -1, fails = 0, failRun = 0;      // a sentence that couldn't be made: tries, and how many in a row skipped
            while (gen == myGen) {
                if (sleepAt > 0 && System.currentTimeMillis() >= sleepAt) {
                    sleepAt = 0;
                    main.post(() -> { pause(); status("Sleep timer: paused.", false); });
                    return;
                }
                if (chapter != ch) return;
                // (splitIdx >= 0: an empty page (size 0) matched splitIdx -1 and waited 60 s for a turn that couldn't come)
                if (kt != null && "kindle".equals(ch.site) && next >= ch.size() && !kindleEnded && splitIdx >= 0 && splitIdx == ch.size() - 1) {
                    // Kindle: the page ends inside a sentence, and that sentence is queued whole: the
                    // page turns when the voice gets to the next page's words (splitCheck)
                    long until = System.currentTimeMillis() + 60_000;
                    // (time paused doesn't count: paused on this sentence, the page used to turn by itself after 60 s)
                    while (gen == myGen && !splitTurned && splitIdx == ch.size() - 1 && System.currentTimeMillis() < until) { if (paused) until += 20; heard(ch, marks, myGen); sleep(20); }
                    if (gen != myGen) return;
                    boolean turnNow;
                    synchronized (splitLock) { turnNow = !splitTurned && splitIdx >= 0 && splitIdx == ch.size() - 1; if (turnNow) splitTurned = true; }
                    if (turnNow) kindleMore(ch);   // (never got there: turn anyway)
                    until = System.currentTimeMillis() + 10_000;
                    while (gen == myGen && next >= ch.size() && (kindleBusy || !kindleQueued) && System.currentTimeMillis() < until) { heard(ch, marks, myGen); sleep(40); }
                    if (!kindleBack(myGen, ch, marks)) return;
                }
                else if (kt != null && "kindle".equals(ch.site) && next >= ch.size() && !kindleEnded) {
                    // Kindle: everything on this page is queued. Turn the page only once its last
                    // word has been heard (the screen shows what's being read), then carry on
                    makeNextPageAhead(ch);
                    if (!drain(myGen, ch, marks)) return;
                    Log.i("LoudbookTest", "kindle: page read to its last word, turning");
                    kindleMore(ch);
                    long until = System.currentTimeMillis() + 10_000;
                    while (gen == myGen && next >= ch.size() && (kindleBusy || !kindleQueued) && System.currentTimeMillis() < until) { heard(ch, marks, myGen); sleep(40); }
                    if (!kindleBack(myGen, ch, marks)) return;
                }
                if (next >= ch.size() && "kindle".equals(ch.site) && kindleCh != ch) {
                    // a new Kindle reading is starting (startKindle) and takes over in a moment: not the end of this one
                    // (that stopped playback and the foreground service, and said "End of chapter.", just before it began)
                    long until = System.currentTimeMillis() + 15_000;
                    while (gen == myGen && kindleCh != ch && System.currentTimeMillis() < until) { heard(ch, marks, myGen); sleep(40); }
                    if (gen != myGen) return;
                }
                if (next >= ch.size()) {
                    if (!drain(myGen, ch, marks)) return;          // let the last words finish
                    pos = ch.size();
                    endOfChapter(myGen, ch);
                    return;
                }
                if (next == pos && !voice.ready()) main.post(() -> status("Getting the voice ready…", false));
                if (marks.isEmpty()) { final int here = next; main.post(() -> { if (listener != null && gen == myGen) listener.onSpeaking(ch, here); }); }
                // this sentence first, then the ones after it; forget what's been played. (This used
                // to drop the current sentence while reading ahead, so each one was made twice and
                // waited behind the read-ahead: the pause at every sentence.)
                if (gen != myGen) return;                      // (an old reading: it asked for the new chapter's sentences at its own place)
                Future<Voice.Clip> f = clipFor(next);
                for (int k = 1; k <= READ_AHEAD; k++) clipFor(next + k);
                // Kindle: the rest of the page is all asked for: the next page's first words next (after them, on the same voice thread)
                if (kt != null && "kindle".equals(ch.site) && next + READ_AHEAD >= ch.size() - 1 && splitIdx != ch.size() - 1) makeNextPageAhead(ch);
                final int keepFrom = next - 1;
                // (only the reading still current: an old player thread outliving a seek or a new chapter removed the new
                //  reading's pieces and its quick start)
                if (gen != myGen) return;
                synchronized (clips) { clips.keySet().removeIf(k -> k < keepFrom); fills.keySet().removeIf(k -> k < keepFrom); rests.keySet().removeIf(k -> k < keepFrom); restText.keySet().removeIf(k -> k < keepFrom); restHow.keySet().removeIf(k -> k < keepFrom); }
                quickRamp = null;                              // (the quick start covers the first sentences asked for only)
                if (f == null) return;
                Voice.Clip c = null;
                boolean gem = geminiReads(ch), byPhone = false, retry = false, failed = false;
                long waitFrom = System.currentTimeMillis();
                Future<Voice.Clip> fill = null;
                int liveNext = -1;
                while (gen == myGen) {
                    // Gemini's recording from this sentence is streaming in: play it as it arrives, no
                    // waiting for its sentences to be told apart (the highlight catches up as they are)
                    GeminiBook lb = gem && !filling ? book : null;
                    GeminiBook.Live lv = lb == null ? null : lb.liveAt(next);
                    if (lv != null && lv.bytes >= 72000) { liveNext = playLive(lb, lv, next, ch, myGen, marks); break; }   // (1.5 s in)
                    try { c = f.get(20, java.util.concurrent.TimeUnit.MILLISECONDS); break; }
                    catch (java.util.concurrent.TimeoutException te) { heard(ch, marks, myGen); }
                    catch (Exception e) {
                        if (gen != myGen) return;
                        Log.w(TAG, "sentence failed", e);
                        // made again rather than skipped: a sentence cancelled while it was waited for (a pronunciation fix or
                        // Gemini switched while paused drops every clip) was skipped without a word, and a failed one stayed
                        // kept, so going back to it skipped it again
                        synchronized (clips) {
                            if (clips.get(next) == f) clips.remove(next);
                            // (its first piece failed: made again whole, so not followed by the rest of the pieces)
                            java.util.List<Future<Voice.Clip>> rs = rests.remove(next); restText.remove(next); restHow.remove(next);
                            if (rs != null) for (Future<Voice.Clip> x : rs) x.cancel(false);
                        }
                        if (failAt != next) { failAt = next; fails = 0; }
                        fails++;
                        retry = e instanceof java.util.concurrent.CancellationException ? fails < 20 : fails <= 1;
                        failed = true; c = null; break;
                    }
                    // Gemini hasn't got this sentence yet (a chapter just opened, or Google is slow) and
                    // nothing is left playing: the phone's voice reads until Gemini catches up, rather
                    // than silence. Gemini takes over at the first sentence it has ready.
                    if (gem && fill == null && prefs.getBoolean("gemFill", false) && voice.ready() && queuedSecs() < 0.3
                        && System.currentTimeMillis() - waitFrom > (filling || beforeRequest(ch, next) ? 0 : 1500)) {
                        fill = fillFor(ch, next);
                        for (int k = 1; k <= 2; k++) fillFor(ch, next + k);
                        if (!filling) {
                            Log.i("LoudbookTest", "gemini: not ready at sentence " + next + "; the phone's voice reads meanwhile");
                            trail("Gemini not ready at sentence " + next + ": the phone's voice reads meanwhile");
                            main.post(() -> status("Gemini is getting ready; the phone's voice reads until it is\u2026", false));
                        }
                    }
                    if (fill != null && fill.isDone()) {
                        try { c = fill.get(); byPhone = true; } catch (Exception e) { c = null; }
                        if (c != null) break;
                        fill = null;
                    }
                }
                if (gen != myGen) return;
                if (retry && c == null) { Log.i("LoudbookTest", "sentence " + next + " couldn't be made, trying again"); continue; }
                if (failed && c == null && liveNext < 0) {
                    final int skipped = next;
                    if (++failRun >= 3) {                                   // the voice isn't working: stop, and say so (it went on in silence)
                        main.post(() -> { if (gen == myGen) { stopPlayback(); status("The voice couldn't read three sentences in a row, so reading stopped. Try again, or another voice.", true); } });
                        return;
                    }
                    main.post(() -> status("Couldn't read sentence " + (skipped + 1) + "; going on.", true));
                } else if (c != null) failRun = 0;
                if (liveNext >= 0) {
                    if (firstSoundFor != myGen) logFirstSound(myGen, true, false);
                    next = Math.max(next + 1, liveNext);
                    continue;
                }
                if (gem && c != null && !byPhone && phoneRead.contains(next)) byPhone = true;
                if (gem && c != null) {
                    if (filling && !byPhone) { Log.i("LoudbookTest", "gemini: ready again from sentence " + next); trail("Gemini takes over at sentence " + next); main.post(() -> status("", false)); }
                    filling = byPhone;
                }
                if (c != null && firstSoundFor != myGen) logFirstSound(myGen, gem, byPhone);
                float[] whole = null; long cutAt = 0;          // (a clip cut to start mid-sentence: timed on all of it, see below)
                if (c != null && offsetIdx >= 0) {
                    // (the highlight was moved by hand: on from where the voice was, not the sentence's start)
                    if (offsetIdx == next && gem && !byPhone && offsetSamples > 0 && offsetSamples < c.samples.length - c.rate / 10) {
                        whole = c.samples; cutAt = offsetSamples;
                        c = new Voice.Clip(java.util.Arrays.copyOfRange(c.samples, (int) offsetSamples, c.samples.length), c.rate, c.madeAt, c.ms);
                        clipOffset.put(next, offsetSamples);
                    } else clipOffset.remove(next);
                    offsetIdx = -1;
                } else clipOffset.remove(next);
                if (c != null) {
                    GeminiBook bk = book;
                    if (gem && !byPhone && bk != null && !bk.has(next)) byPhone = true;      // (not Gemini's: it isn't in the recording)
                    String said = c.src != null ? c.src : "the phone's voice";
                    srcOf.put(next, gem && !byPhone ? "Gemini, " + (bk != null ? bk.describe(next) : "") : gem ? said + " (Gemini not ready)" : said);
                    Log.i("LoudbookTest", "clip " + next + ": " + Math.round(c.seconds() * 100) / 100.0 + " s" + (!gem ? "" : byPhone ? ", phone's voice" : ", gemini"));
                    if (next == pos) main.post(() -> status("", false));
                    // another sample rate (the PC's voice failing over to the phone's): let the old track play out first. It
                    // was released with up to half a second unheard, and its marks (frame numbers) froze the highlight
                    // (a scene break's silence is made at Kokoro's rate: with another voice playing, it's made at that one's instead of
                    // changing the track twice, which left a gap)
                    if (track != null && track.getSampleRate() != c.rate && c.ms == 0 && Voice.silent(c))
                        c = new Voice.Clip(new float[(int) ((long) c.samples.length * track.getSampleRate() / c.rate)], track.getSampleRate(), c.madeAt, 0);
                    if (track != null && track.getSampleRate() != c.rate) { if (!drain(myGen, ch, marks)) return; heard(ch, marks, myGen); marks.clear(); }
                    AudioTrack t = ensureTrack(c.rate);
                    current = c;
                    try {
                        // (a cut clip is timed on the whole recording of the sentence, then shifted: timing the cut part alone
                        // spread the whole sentence's text over its end, so the mark restarted at the first word)
                        SpeechTiming st = SpeechTiming.of(ch.chunks.get(next).text, ch.chunks.get(next).say, whole != null ? whole : c.samples, c.rate);
                        if (cutAt > 0) st = st.from(cutAt);
                        timings.put(next, st);
                        Log.i("LoudbookTest", "timing " + next + ": speech " + st.speechStart * 1000 / c.rate + "-" + st.speechEnd * 1000 / c.rate + " ms of "
                            + c.samples.length * 1000L / c.rate + ", " + st.matched + " of " + SpeechTiming.breaks(ch.chunks.get(next).text).size() + " pauses matched");
                    } catch (Throwable e) { timings.remove(next); }
                    boolean pieces = whole == null && rests.containsKey(next);
                    // (the first piece of a sentence made in pieces: its mark is stretched over the rest by letters, and timed
                    //  on the whole sentence once the rest is made; streamRest)
                    if (pieces) timings.remove(next);
                    long[] hm = new long[]{framesWritten, next, c.samples.length, 1};   // (1: a whole clip, timed by its sound)
                    if (pieces) { int letters = ch.chunks.get(next).say.length(), first = Math.max(1, headLetters(next, letters)); hm[2] = (long) c.samples.length * Math.max(letters, first) / first; hm[3] = 0; }
                    marks.add(hm);
                    if (!stream(t, c, myGen, ch, marks)) return;
                    if (pieces && !streamRest(next, c, hm, t, myGen, ch, marks)) return;
                    if (!rest(t, gapAfter(ch, next), myGen, ch, marks)) return;
                }
                next++;
            }
        } catch (Throwable t) {
            Log.e(TAG, "player", t);
            // (and shown as stopped: it stayed "playing", with nothing to hear, and play did nothing)
            main.post(() -> { if (gen == myGen) stopPlayback(); status("Playback stopped: " + t.getMessage(), true); });
        }
    }

    private long audioFailAt;
    private int audioFails;
    /** Test builds (chapter-test): the next write to the audio output fails as if the audio server had died. */
    private volatile boolean failNextWrite;
    /** Test builds (chapter-test): paused two minutes ago, as far as play is concerned. */
    void testPausedLong() {
        if (paused && pausedAt > 0) pausedAt -= 120_000;
        Log.i("LoudbookTest", "test: paused two minutes (" + (paused ? "paused" : "not paused") + ")");
    }

    void testAudioFail() { if (KindleService.testBuild()) { failNextWrite = true; Log.i("LoudbookTest", "test: the next audio write fails"); } }
    /**
     * The audio output refused what was written (AudioTrack error, e.g. -6 dead object: the phone's audio server restarted,
     * or the output changed under it). The player used to stop there without a word, still showing "playing" with nothing
     * heard. Now: a new AudioTrack and the sentence again; after 3 failures within a minute it stops and says so.
     */
    private void audioFailed(int code, int myGen) {
        if (gen != myGen) return;
        Log.w(TAG, "audio write failed: " + code);
        Log.i("LoudbookTest", "audio write failed (" + code + "): reading on from the sentence on a new audio track");
        main.post(() -> {
            if (gen != myGen || !playing) return;
            long now = System.currentTimeMillis();
            if (now - audioFailAt > 60_000) audioFails = 0;
            audioFailAt = now;
            AudioTrack old = track;
            track = null;
            stopPlayback();
            if (old != null) { try { old.release(); } catch (Exception ignored) { } }
            if (++audioFails > 3) { status("Playback stopped: the phone's audio output failed (error " + code + "). Tap play to try again.", true); return; }
            play();
        });
    }

    /** Queues one sentence's audio behind whatever is already playing. false = interrupted. */
    private boolean stream(AudioTrack t, Voice.Clip c, int myGen, Chapter ch, java.util.ArrayDeque<long[]> marks) {
        // (a clip made at another speed than the last one (a chapter made ahead at 1x, read at 1.5x: its sentences and the
        //  ones the voice makes now): the track's rate changes only once what's queued has played, or the end of the last
        //  sentence (about half a second) came at the new one's rate)
        if (Math.abs(c.madeAt - rateMadeAt) > 0.001) {
            long until = System.currentTimeMillis() + 3000;
            while (gen == myGen && System.currentTimeMillis() < until && (paused || t.getPlayState() == AudioTrack.PLAYSTATE_PLAYING)) {
                if (paused) { sleep(40); until += 40; continue; }
                if ((t.getPlaybackHeadPosition() & 0xffffffffL) >= framesWritten - 32) break;
                sleep(10);
            }
            if (gen != myGen) return false;
            rateMadeAt = c.madeAt;
        }
        applyRate(t, c);
        float[] s = c.samples;
        int off = 0;
        while (off < s.length) {
            if (gen != myGen) return false;
            if (paused) { sleep(40); continue; }
            if (t.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) t.play();
            int n = t.write(s, off, Math.min(2048, s.length - off), AudioTrack.WRITE_BLOCKING);
            if (failNextWrite) { failNextWrite = false; n = AudioTrack.ERROR_DEAD_OBJECT; }
            if (n < 0) { audioFailed(n, myGen); return false; }
            off += n;
            if (gen == myGen) framesWritten += n;          // (an old player's last write, after a seek: not the new one's frames)
            heard(ch, marks, myGen);
        }
        return gen == myGen;
    }

    /**
     * The pause after a piece of text, like a reader would leave: a full stop gets a proper
     * beat, a new paragraph a little more, a comma-split piece only a breath. Scaled by the
     * "pause between sentences" setting and shortened at higher speeds.
     */
    private double gapAfter(Chapter ch, int i) {
        if (i + 1 >= ch.size()) return 0;
        GeminiBook b = book;
        if (b != null && !filling && b.joined(i) && prefs.getBoolean("cloudOn", false)) return 0;   // Gemini's own pause is in the recording
        Chapter.Chunk now = ch.chunks.get(i), nx = ch.chunks.get(i + 1);
        String t = now.text.trim().replaceAll("[\"'\u201d\u2019)\\]*]+$", "");
        double g;
        if (now.block == -1) g = 0.75;                                  // after the chapter title
        else if (nx.block != now.block) g = 0.6;                        // new paragraph
        else if (t.matches("(?s).*[.!?\u2026]$")) g = 0.38;            // end of a sentence
        else if (t.matches("(?s).*[,;:\u2014\u2013-]$")) g = 0.16;    // a long sentence split at a comma
        else g = 0.1;
        return g * pauseScale / Math.max(0.6, speed);
    }
    float pauseScale = 1f;
    void setPauseScale(float f) { pauseScale = f; prefs.edit().putFloat("pauseScale", f).apply(); }

    /** Queues silence (a pause between sentences) behind what's playing. false = interrupted. */
    private boolean rest(AudioTrack t, double secs, int myGen, Chapter ch, java.util.ArrayDeque<long[]> marks) {
        int frames = (int) (secs * t.getSampleRate());
        if (frames <= 0) return gen == myGen;
        float[] z = new float[Math.min(frames, 2048)];
        while (frames > 0) {
            if (gen != myGen) return false;
            if (paused) { sleep(40); continue; }
            int n = t.write(z, 0, Math.min(z.length, frames), AudioTrack.WRITE_BLOCKING);
            if (n < 0) { audioFailed(n, myGen); return false; }
            frames -= n; if (gen == myGen) framesWritten += n;
            heard(ch, marks, myGen);
        }
        return gen == myGen;
    }

    /** Moves the highlight (and saved place) to the sentence now coming out of the speaker. */
    /** Kindle: the voice has got to the words on the next page (in the sentence over the page break): turn now. */
    private void splitCheck(Chapter ch, AudioTrack t) {
        int si = splitIdx;
        if (si < 0 || splitTurned || heardIdx != si || kt == null || !"kindle".equals(ch.site)) return;
        float f = heardFrac(t);
        float secs = heardLen / (float) Math.max(1, t.getSampleRate());
        float lead = secs > 0 ? Math.min(0.15f, 0.25f / secs) : 0f;              // (the turn takes a moment to show)
        if (f < splitFrac - lead) return;
        synchronized (splitLock) { if (splitTurned || splitIdx != si) return; splitTurned = true; }
        Log.i("LoudbookTest", "kindle: the voice is at the next page's words (" + Math.round(f * 100) + "% of sentence " + si + "), turning");
        kindleMore(ch);
    }

    private void heard(Chapter ch, java.util.ArrayDeque<long[]> marks, int myGen) {
        AudioTrack t = track;
        if (t != null && sleepAt > 0) {
            // sleep timer: fade out gently over the last fifteen seconds, rather than stop dead
            long left = sleepAt - System.currentTimeMillis();
            if (left < 15_000) { try { t.setVolume(Math.max(0.05f, left / 15_000f)); } catch (Exception ignored) { } }
        }
        if (t != null) splitCheck(ch, t);
        if (t == null || marks.isEmpty()) return;
        long head = t.getPlaybackHeadPosition() & 0xffffffffL;
        int reached = -1;
        while (!marks.isEmpty() && head >= marks.peek()[0]) {
            long[] m = marks.poll();
            reached = (int) m[1];
            heardStart = m[0]; heardLen = m.length > 2 ? m[2] : 0; heardIdx = reached;
            SpeechTiming st = timings.get(reached);
            heardTiming = st != null && m.length > 3 && m[3] == 1 ? st : null;
        }
        if (reached < 0 || gen != myGen) return;
        final int here = reached;
        pos = here;
        if (here != trailHeard) {
            trailHeard = here;
            Chapter.Chunk tc = ch.chunks.get(here);
            String src = srcOf.get(here);
            if (src != null && ch == chapter) heardSrc.put(here, src);
            trail("hearing " + here + " \"" + clip40(tc.text) + "\"" + (src != null ? ": " + src : ""));
        }
        { Chapter.Chunk cc = ch.chunks.get(here); String said = cc.text;
          Log.i("LoudbookTest", ("kindle".equals(ch.site) ? "kindle " : "") + "speaking " + here + ": " + (said.length() > 60 ? said.substring(0, 60) : said)
              + (cc.say.equals(cc.text) ? "" : "  [said: " + (cc.say.length() > 70 ? cc.say.substring(0, 70) : cc.say) + "]")); }
        if (cloudAsk() && here != aheadAsked && !"kindle".equals(ch.site)) {
            aheadAsked = here;
            waiters.submit(() -> { try { recordAhead(ch, here); } catch (Throwable e) { Log.w(TAG, "record ahead", e); } return null; });
            // (the next chapter's text, for packing it in: the screen's browser loads it if the quiet one couldn't)
            if (here > ch.size() / 2 && ch.nextUrl != null && autoNext && nextCh == null && !ch.nextUrl.equals(prefetchAsked)) {
                prefetchAsked = ch.nextUrl;
                main.post(() -> { if (listener != null) listener.onPrefetch(ch.nextUrl); });
            }
        }
        if (here >= ch.size() - 4 && ch.nextUrl != null && autoNext && nextCh != null) premakeNext();
        if (here > 0 && here % 15 == 0 && ch.nextUrl != null && autoNext && nextCh == null) main.post(() -> preloadAgain(ch));
        main.post(() -> { if (listener != null && gen == myGen) listener.onSpeaking(ch, here); if (gen == myGen) state(); });
        if (here % 3 == 0) saveProgress();
    }

    /** Waits for everything queued to be heard. false = interrupted. */
    private boolean drain(int myGen, Chapter ch, java.util.ArrayDeque<long[]> marks) {
        AudioTrack t = track;
        if (t == null) return gen == myGen;
        long lastHead = -1, stuckSince = System.currentTimeMillis();
        while (gen == myGen) {
            if (paused) { sleep(40); stuckSince = System.currentTimeMillis(); continue; }
            heard(ch, marks, myGen);
            long head = t.getPlaybackHeadPosition() & 0xffffffffL;
            if (head >= framesWritten - 32) return true;
            if (head != lastHead) { lastHead = head; stuckSince = System.currentTimeMillis(); }
            else if (System.currentTimeMillis() - stuckSince > 1500) return true;   // the track stalled: don't hang
            sleep(15);
        }
        return false;
    }

    private void endOfChapter(int myGen, Chapter ch) {
        saveProgress();
        boolean go = autoNext && ch.nextUrl != null;
        main.post(() -> {
            if (gen != myGen) return;
            if (go) {
                if (stopAtChapterEnd) { stopAtChapterEnd = false; pendingPauseAfterTurn = true; }
                status("Turning the page…", false);
                turnTo(ch, myGen);
            } else {
                stopPlayback();
                dropForeground(false);
                status(ch.nextUrl == null ? "That's the latest chapter — you're caught up. Loudbook will tell you when the next one is out." : "End of chapter.", false);
                if (ch.nextUrl == null && ch.url.startsWith("http")) { saveProgress(); NewChapters.caughtUp(this, ch); NewChapters.schedule(this); }
                if (listener != null) listener.onFinished(ch);
            }
        });
    }
    boolean pendingPauseAfterTurn = false;

    /** Play with nothing open: carry on with the story last read, where it was left. */
    private boolean resuming;
    private void resumeLast() {
        String last = prefs.getString("lastUrl", "");
        if (last.isEmpty() || !last.startsWith("http")) { status("Open a chapter first.", false); return; }
        if (resuming) return;
        resuming = true;
        status("Opening where you left off\u2026", false);
        main.post(() -> fetcher().get(last, (c, err) -> {
            resuming = false;
            if (destroyed) return;
            if (c == null) { status("Couldn't open your last chapter (" + err + "). Open it in Loudbook.", true); return; }
            if (chapter != null) return;                                   // something else was opened meanwhile
            if (c.size() > 0 && savedPos(last, c) >= c.size()) {                // that chapter was read to the end
                if (c.nextUrl != null) { resumeNext(c); return; }
                setChapter(c, c.size() - 1, false);
                if (listener != null) listener.onOpened(c);
                status(caughtUpLine(c), false);
                return;
            }
            setChapter(c, Math.min(savedPos(last, c), Math.max(0, c.size() - 1)), true);
            if (listener != null) listener.onOpened(c);
        }));
    }

    /** The last chapter was finished and there's one after it now (a new chapter, or reading stopped at the end): read that. */
    private void resumeNext(Chapter done) {
        resuming = true;
        status("On to the next chapter\u2026", false);
        fetcher().get(done.nextUrl, (n, err) -> {
            resuming = false;
            if (chapter != null || destroyed) return;                       // (destroyed: the "stopped" answer as it closes)
            if (n == null || n.size() == 0) {                                // can't load it: stay on the last one
                setChapter(done, done.size() - 1, false);
                if (listener != null) listener.onOpened(done);
                status("Couldn't open the next chapter (" + err + "). Try again in a moment.", true);
                return;
            }
            Log.i("LoudbookTest", "resumed with the next chapter: " + n.url);
            setChapter(n, Math.min(savedPos(n.url, n), n.size() - 1), true);
            if (listener != null) listener.onOpened(n);
        });
    }
    static String caughtUpLine(Chapter c) {
        String f = c.fiction == null || c.fiction.trim().isEmpty() ? "this story" : c.fiction.trim();
        return "You're caught up on " + f + ". Loudbook will tell you when the next chapter is out.";
    }

    // ---------------------------------------------------------------- the next chapter, ahead of time
    private ChapterFetcher fetcher;
    private volatile Chapter nextCh;                 // the chapter after the playing one, once loaded
    private volatile String nextFor;                 // the address it was loaded from
    private final Map<Integer, Future<Voice.Clip>> nextClips = new HashMap<>();   // its first sentences, made ahead
    private String nextClipsUrl;
    private int nextClipsSid = -1;
    private float nextClipsSpeed;

    private ChapterFetcher fetcher() { if (fetcher == null) fetcher = new ChapterFetcher(this); return fetcher; }

    /** Loads the next chapter's text in the background while this one plays (it costs nothing). */
    private void preloadNext(Chapter ch) {
        if (ch == null || ch.nextUrl == null || !autoNext || "kindle".equals(ch.site)) return;
        final String url = ch.nextUrl;
        if (url.equals(nextFor) && nextCh != null) return;
        main.post(() -> {
            if (fetcher().busyWith(url)) return;
            fetcher().get(url, (c, err) -> {
                if (c == null) { Log.w(TAG, "next chapter ahead: " + err); return; }
                Chapter now = chapter;
                if (now != null && url.equals(now.nextUrl)) { nextFor = url; nextCh = c; }
                aheadFrom(c, aheadChapters() - 1);
                pcAhead();
            });
        });
    }

    // the next chapter didn't load ahead (no signal, or the site was slow): try again now and then
    // while this one plays, so the page turn doesn't wait for it (at most 3 more tries a chapter)
    private String againFor;
    private int againTries;
    private void preloadAgain(Chapter ch) {
        if (chapter != ch || nextCh != null || ch.nextUrl == null) return;
        if (!ch.nextUrl.equals(againFor)) { againFor = ch.nextUrl; againTries = 0; }
        if (againTries >= 3 || fetcher().busyWith(ch.nextUrl)) return;
        againTries++;
        Log.i("LoudbookTest", "next chapter ahead: trying again (" + againTries + ")");
        preloadNext(ch);
    }

    static final int AHEAD = 3, AHEAD_BEST = 8;
    /** How many chapters' text to load ahead: more when the PC records them ahead with its best voice. */
    private int aheadChapters() { return bestOnPc() ? AHEAD_BEST : AHEAD; }

    // ---------------------------------------------------------------- best quality on the PC: sentences made ahead
    private final ExecutorService aheadSender = Executors.newSingleThreadExecutor();
    private volatile String aheadSent = "";
    private volatile long aheadSentAt;
    /** "PC voice: best quality" is chosen, the PC is in use and Gemini isn't reading. */
    boolean bestOnPc() { return "best".equals(prefs.getString("pcEngine", "natural")) && voice.pcLink() != null && !cloudOn(); }
    /**
     * Sends the PC the rest of this chapter and the chapters loaded after it, sentence by sentence just as they'll be asked
     * for, so it records them with its best voice while this one plays (it answers from those recordings at once). Main thread.
     */
    void pcAhead() {
        if (!bestOnPc() || !voice.mainReads()) return;           // (only the main PC records ahead: a backup reads live)
        final Chapter ch = chapter;
        if (ch == null || "kindle".equals(ch.site) || "text".equals(ch.site) && ch.size() == 0) return;
        final java.util.List<Chapter> chs = new java.util.ArrayList<>();
        chs.add(ch);
        Chapter c = ch;
        while (c != null && c.nextUrl != null && chs.size() <= AHEAD_BEST) {
            Chapter n = c.nextUrl.equals(nextFor) && nextCh != null ? nextCh : fetcher().ready(c.nextUrl);
            if (n == null || chs.contains(n)) break;
            chs.add(n); c = n;
        }
        final int from = Math.max(0, Math.min(pos, ch.size()));
        final int want = sid;
        final String rec = prefs.getString("pcVoice", "");
        final boolean dual = twoVoices();
        StringBuilder sig = new StringBuilder(rec).append('|').append(want).append('|').append(dual).append('|').append(from);
        for (Chapter x : chs) sig.append('|').append(x.url).append(':').append(x.size());
        final String key = sig.toString();
        if (key.equals(aheadSent) && System.currentTimeMillis() - aheadSentAt < 10 * 60_000) return;
        aheadSent = key; aheadSentAt = System.currentTimeMillis();
        aheadSender.submit(() -> {
            PcLink l = voice.mainLink();
            if (l == null) return null;
            java.util.List<String[]> items = new java.util.ArrayList<>();
            int letters = 0;
            for (int k = 0; k < chs.size() && items.size() < 6000 && letters < 700_000; k++) {
                Chapter x = chs.get(k);
                for (int i = k == 0 ? from : 0; i < x.size() && items.size() < 6000 && letters < 700_000; i++)
                    for (String[] p : piecesFor(x, i, want, dual)) { items.add(p); letters += p[0].length() + (p[1] == null ? 0 : p[1].length()); }
            }
            try {
                int[] r = l.ahead(items, rec.isEmpty() ? null : rec, 20000);
                Log.i("LoudbookTest", "pc ahead: " + r[0] + " sentences of " + chs.size() + " chapters sent, " + r[1] + " made already");
            } catch (Exception e) {
                Log.w(TAG, "pc ahead: " + e.getMessage());
                aheadSent = "";                                  // (tried again at the next play or chapter loaded)
            }
            return null;
        });
    }
    /**
     * The pieces sentence i is read in: {text, text for Kokoro or null, speaker} each, as makeVoiced asks the voice for them
     * (with the second voice, its quoted parts on their own in the other voice).
     */
    java.util.List<String[]> piecesFor(Chapter ch, int i, int want, boolean dual) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        String text = ch.chunks.get(i).say;
        java.util.List<String[]> parts = null;
        if (dual) {
            parts = Dialogue.split(text, Dialogue.openAt(ch, i), Dialogue.singles(ch, i), Dialogue.after(ch, i), Dialogue.dashes(ch, i));
            if (parts.size() == 1) parts = java.util.Collections.singletonList(new String[]{text, parts.get(0)[1]});
        } else parts = java.util.Collections.singletonList(new String[]{text, "n"});
        int other = dialogueVoice(want);
        for (String[] p : parts) {
            String t = p[0];
            if (t.length() > 2000 || !t.codePoints().anyMatch(Character::isLetterOrDigit)) continue;
            String k = Chapter.forKokoro(t);
            out.add(new String[]{t, k.equals(t) ? null : k, String.valueOf("q".equals(p[1]) ? other : want)});
        }
        return out;
    }
    /** Loads a few more chapters' text after this one, one at a time, so reading goes on without a signal. */
    private void aheadFrom(Chapter c, int more) {
        if (more <= 0 || c == null || c.nextUrl == null || fetcher().ready(c.nextUrl) != null) {
            if (more > 0 && c != null && c.nextUrl != null) aheadFrom(fetcher().ready(c.nextUrl), more - 1);
            return;
        }
        final String url = c.nextUrl;
        main.postDelayed(() -> {
            Chapter now = chapter;
            if (now == null || fetcher().busyWith(url) || fetcher().busyWith(now.nextUrl)) return;
            fetcher().get(url, (n, err) -> { if (n != null) { aheadFrom(n, more - 1); pcAhead(); } });
        }, 3000);
    }

    /** Near the end of a chapter: makes the next one's first sentences, so it starts straight away. */
    private void premakeNext() {
        Chapter n = nextCh;
        if (n == null || cloudOn()) return;              // (Gemini records whole chapters; see gemPrefetch)
        synchronized (clips) {
            if (n.url.equals(nextClipsUrl) && nextClipsSid == sid && nextClipsSpeed == speed) return;
            for (Future<Voice.Clip> f : nextClips.values()) f.cancel(false);
            nextClips.clear();
            nextClipsUrl = n.url; nextClipsSid = sid; nextClipsSpeed = speed;
            final int want = sid; final float sp = speed;
            for (int k = 0; k < Math.min(3, n.size()); k++) {
                final String text = n.chunks.get(k).say;
                final int kk = k;
                // (a book chapter the PC recorded: its own recording, see clipFor)
                nextClips.put(k, synth.submit(() -> {
                    Voice.Clip c = BookAudio.clip(this, n, kk, want);
                    return learned(c != null ? c : makeHere(text, want, sp), want);
                }));
            }
        }
        Log.i("LoudbookTest", "making the start of " + n.url + " ahead");
    }

    /** The chapter ended: go on to the next, loaded ahead if it's ready. Main thread. */
    private void turnTo(Chapter ch, int myGen) {
        Chapter n = nextCh;
        if (n != null && ch.nextUrl.equals(nextFor)) { turned(ch, n); return; }
        fetcher().get(ch.nextUrl, (c, err) -> {
            if (gen != myGen || chapter != ch) return;
            if (c != null) { turned(ch, c); return; }
            Log.w(TAG, "next chapter: " + err);
            Log.i("LoudbookTest", "next chapter failed: " + err);
            // the screen's own browser has a go (it can show a site's check to the user)
            if (listener != null) listener.onNeedChapter(ch.nextUrl);
            else { status("Couldn't open the next chapter (" + err + "). Open Loudbook to carry on.", true); stopPlayback(); }
        });
    }

    /**
     * The next-chapter button: when the next chapter's text is loaded already (and maybe its first sentences made), go on
     * to it now, reading if go, rather than waiting for the page to load and be read again on screen (the listener shows
     * it). false: not loaded ahead; the caller opens the page as before. Main thread.
     */
    boolean turnNext(boolean go) {
        Chapter cur = chapter, n = nextCh;
        if (cur == null || n == null || cur.nextUrl == null || !cur.nextUrl.equals(nextFor) || "kindle".equals(cur.site)) return false;
        saveProgress();
        pendingPauseAfterTurn = !go;
        Log.i("LoudbookTest", "next chapter button: " + n.url + " was loaded ahead, read now");
        turned(cur, n, go);
        return true;
    }

    private void turned(Chapter from, Chapter n) { turned(from, n, !pendingPauseAfterTurn && !paused); }
    private void turned(Chapter from, Chapter n, boolean go) {
        boolean byButton = pendingPauseAfterTurn && !go && from == chapter && !(playing && !paused);
        pendingPauseAfterTurn = false;
        Map<Integer, Future<Voice.Clip>> pre = null;
        synchronized (clips) {
            if (n.url.equals(nextClipsUrl) && nextClipsSid == sid && nextClipsSpeed == speed) pre = new HashMap<>(nextClips);
            nextClips.clear(); nextClipsUrl = null;
        }
        nextCh = null; nextFor = null;
        turnedTo = n; turnedPre = pre != null ? pre.size() : 0;
        Log.i("LoudbookTest", "turned to " + n.url + " (" + (pre != null ? pre.size() : 0) + " sentences made ahead), play " + go);
        setChapter(n, 0, go, pre);
        if (!go && !byButton) status("Stopped at the end of the chapter. The next one is ready.", false);
        if (listener != null) listener.onTurned(from, n);
    }

    private AudioTrack ensureTrack(int rate) {
        if (track != null && track.getSampleRate() == rate) return track;
        if (track != null) track.release();
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        track = new AudioTrack.Builder()
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(Math.max(min * 4, rate * 2))   // ~0.5 s of floats
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build();
        if (Build.VERSION.SDK_INT >= 31) {
            // after running dry (a slow sentence), start again as soon as a little audio is in
            try { track.setStartThresholdInFrames(rate / 20); } catch (Exception e) { Log.w(TAG, "threshold", e); }
        }
        framesWritten = 0;
        return track;
    }

    /** Speed changes apply to what's playing now: faster/slower with the pitch kept. */
    private void applyRate(AudioTrack t, Voice.Clip c) {
        try {
            float r = Math.max(0.5f, Math.min(2.5f, speed / c.madeAt));
            t.setPlaybackParams(new PlaybackParams().setSpeed(r).setPitch(1f));
        } catch (Exception e) { Log.w(TAG, "rate", e); }
    }

    /** Writes one clip and waits until it has been heard (the voice preview). false = interrupted. */
    private boolean writeClip(AudioTrack t, Voice.Clip c, int myGen) {
        applyRate(t, c);
        float[] s = c.samples;
        int off = 0;
        while (off < s.length) {
            if (gen != myGen) return false;
            // (no wait while paused: only samples come here, and a sample tapped while reading is paused plays anyway)
            int n = t.write(s, off, Math.min(4096, s.length - off), AudioTrack.WRITE_BLOCKING);
            if (n < 0) return false;
            off += n;
        }
        framesWritten += s.length;
        while (gen == myGen) {
            long head = t.getPlaybackHeadPosition() & 0xffffffffL;
            if (head >= framesWritten - 32) return true;
            sleep(15);
        }
        return false;
    }

    private static void sleep(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ignored) {} }

    // ---------------------------------------------------------------- audio focus, notification
    /**
     * One focus request for the life of the service. (A new request each time playback restarted
     * made Android tell the previous one it had lost focus, which paused the new chapter right
     * after a page turn, or after skipping a sentence.)
     */
    private boolean requestFocus() {
        if (focus == null) focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(change -> main.post(() -> {
                if (destroyed) return;          // (a call ending after the app was swiped away started reading in the dead service)
                if (change == AudioManager.AUDIOFOCUS_LOSS) { pausedForFocus = false; pause(); }
                else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    if (playing && !paused) { pause(); pausedForFocus = true; }
                } else if (change == AudioManager.AUDIOFOCUS_GAIN && pausedForFocus) { pausedForFocus = false; play(); }
            })).build();
        return audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private PendingIntent action(String act, int code) {
        Intent i = new Intent(this, ReaderService.class).setAction(act);
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        boolean on = playing && !paused;
        Notification.Builder b = new Notification.Builder(this, "reading")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(chapter != null ? chapter.title : "Loudbook")
            .setContentText(chapter != null ? chapter.fiction : "")
            .setContentIntent(content)
            .setOngoing(on)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_back), "Back", action(ACT_BACK, 1)).build())
            .addAction(new Notification.Action.Builder(Icon.createWithResource(this, on ? R.drawable.ic_pause : R.drawable.ic_play), on ? "Pause" : "Play", action(ACT_TOGGLE, 2)).build())
            .addAction(new Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_fwd), "Forward", action(ACT_FWD, 3)).build())
            .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken()).setShowActionsInCompactView(0, 1, 2));
        return b.build();
    }

    private void goForeground() {
        Notification n = buildNotification();
        // with voice commands on, the microphone joins the foreground service so "play" and
        // "pause" still work with the screen off. Android only allows that while the app is open.
        boolean wantMic = Build.VERSION.SDK_INT >= 30 && commandsOn() && micAllowed() && appVisible;
        if (!foreground || (wantMic && !micInForeground)) {
            try { startService(new Intent(this, ReaderService.class)); } catch (Exception ignored) { }
            try {
                if (wantMic) {
                    try {
                        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
                        micInForeground = true;
                    } catch (Exception e) {
                        Log.w(TAG, "microphone in foreground refused", e);
                        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                    }
                } else if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(NOTIF_ID, n);
                foreground = true;
            } catch (Exception e) {
                Log.w(TAG, "foreground refused", e);           // started from the background: keep going without it
            }
        } else getSystemService(NotificationManager.class).notify(NOTIF_ID, n);
        updateListening();
    }
    private void dropForeground(boolean remove) {
        if (!foreground) return;
        stopForeground(remove ? STOP_FOREGROUND_REMOVE : STOP_FOREGROUND_DETACH);
        foreground = false;
        micInForeground = false;
        updateListening();
    }

    // ---------------------------------------------------------------- voice commands
    final VoiceCommands commands = new VoiceCommands();
    private final java.util.concurrent.ExecutorService cmdThread = Executors.newSingleThreadExecutor();
    private boolean appVisible = false, micInForeground = false;
    String lastHeard = "";
    private android.media.ToneGenerator beeper;

    boolean commandsOn() { return prefs.getBoolean("voiceCmds", false); }
    boolean micAllowed() { return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED; }

    /** The Loudbook screen opened or closed. */
    void setAppVisible(boolean v) {
        appVisible = v;
        if (v && foreground && !micInForeground && commandsOn() && micAllowed()) goForeground();
        else updateListening();
    }

    /** Listens while Loudbook is on screen, or while it's reading (or paused) in the background. */
    void updateListening() {
        boolean want = !quiet && System.currentTimeMillis() >= micHeldUntil && commandsOn() && micAllowed() && VoiceCommands.downloaded(this) && VoiceCommands.profile(this) != null
            && (appVisible || (foreground && (micInForeground || Build.VERSION.SDK_INT < 30)));
        cmdThread.submit(() -> {
            try {
                if (!want) { commands.stop(); return; }
                if (commands.listening()) return;
                commands.load(this);
                commands.start(this, cmdHandler);
            } catch (Throwable t) {
                Log.w(TAG, "voice commands", t);
                main.post(() -> status("Voice commands couldn't start: " + t.getMessage(), true));
            }
        });
    }
    /** Stops listening for a while (voice setup uses the microphone). */
    void holdListening(boolean hold) {
        // (at most 3 minutes, in case the screen that held it closed without letting go)
        micHeldUntil = hold ? System.currentTimeMillis() + 180_000 : 0;
        if (hold) cmdThread.submit(commands::stop); else updateListening();
    }
    /** Voice setup or a recording has the mic until then: listening doesn't start again meanwhile (the screen turning off and on, reading starting). */
    private volatile long micHeldUntil;

    private final VoiceCommands.Handler cmdHandler = new VoiceCommands.Handler() {
        @Override public void onCommand(String word, float score) {
            lastHeard = String.format(java.util.Locale.US, "\u201c%s\u201d (match %.2f)", word, score);
            main.post(() -> runCommand(word));
        }
        @Override public void onRejected(String word, float score, float reader) {
            lastHeard = String.format(java.util.Locale.US, "\u201c%s\u201d, ignored: %s (match %.2f)", word,
                reader >= score ? "the reading voice" : "not your voice", score);
        }
    };

    void runCommand(String word) {
        try {
            if (beeper == null) beeper = new android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 30);
            beeper.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 80);
        } catch (Exception ignored) { }
        if (chapter == null) { status("Heard \u201c" + word + "\u201d, but no chapter is open.", false); return; }
        switch (word) {
            case "play": play(); break;
            case "pause": pause(); break;
            case "back": step(pos - 1); break;
            case "forward": step(pos + 1); break;
            case "beginning": step(0); break;
            case "end": step(chapter.size() - 1); break;
            default: return;
        }
        status("Heard \u201c" + word + "\u201d", false);
    }

    private android.graphics.Bitmap art;
    /** Loudbook's picture for the lock screen, the car and the headphones' app. */
    private android.graphics.Bitmap art() {
        if (art == null) try { art = android.graphics.BitmapFactory.decodeResource(getResources(), R.mipmap.ic_launcher); } catch (Exception ignored) { }
        return art;
    }

    private void updateMetadata() {
        if (chapter == null) return;
        session.setMetadata(new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, chapter.title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, chapter.fiction)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "Loudbook")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, msAt(chapter, chapter.size()))
            .putBitmap(MediaMetadata.METADATA_KEY_ART, art()).build());
    }

    /**
     * The chapter as a timeline (so the Assistant, the lock screen and car screens can seek): each
     * sentence takes time in proportion to its length, about 15 characters a second.
     */
    static long msAt(Chapter c, int i) {
        long chars = 0;
        for (int k = 0; k < Math.min(i, c.size()); k++) chars += c.chunks.get(k).text.length() + 4;
        return chars * 1000 / 15;
    }
    static int sentenceAt(Chapter c, long ms) {
        int i = 0;
        while (i + 1 < c.size() && msAt(c, i + 1) <= ms) i++;
        return i;
    }

    private void state() {
        boolean on = playing && !paused;
        commands.readerPlaying = on;
        // paused: the phone may sleep (the player thread only waits then); held again on play. Otherwise a pause
        // (headphones out, the sleep timer, a call) kept the processor awake for up to 6 hours
        try {
            if (on) { if (!wake.isHeld()) wake.acquire(6 * 60 * 60 * 1000L); }
            else if (wake.isHeld()) wake.release();
        } catch (RuntimeException e) { Log.w(TAG, "wake lock", e); }
        session.setPlaybackState(new PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
                | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_STOP
                | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
                | PlaybackState.ACTION_PLAY_FROM_SEARCH | PlaybackState.ACTION_PLAY_FROM_MEDIA_ID)
            .setState(on ? PlaybackState.STATE_PLAYING : playing ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_STOPPED,
                chapter != null ? msAt(chapter, pos) : PlaybackState.PLAYBACK_POSITION_UNKNOWN, on ? speed : 0f).build());   // (the car's / lock screen's bar moves at the reading speed)
        // stays in the foreground while paused and across page turns (a background app may not
        // re-enter it); it lets go only when the story is finished or the reader is closed
        if (foreground) getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification());
        final boolean busy = voiceLoading;
        main.post(() -> { if (listener != null) listener.onState(on, busy); });
    }

    private void status(String s, boolean err) {
        main.post(() -> { if (listener != null) listener.onStatus(s, err); });
    }

    // ---------------------------------------------------------------- progress
    // ---------------------------------------------------------------- what happened, step by step
    /**
     * Since play was last pressed: which sentence was heard when, in which voice, and from where
     * in Gemini's recording (with the words the recogniser heard there), the requests, and any
     * highlight moved by hand. Settings > Gemini timing shows it, so a highlight that went out of
     * step can be traced. The first lines after play are kept, then the latest.
     */
    private final java.util.List<String> trailHead = new java.util.ArrayList<>();
    private final java.util.ArrayDeque<String> trailTail = new java.util.ArrayDeque<>();
    private volatile long trailFrom;
    private volatile int trailHeard = -1;
    /** Where each queued sentence's sound comes from, for the trail. */
    private final java.util.Map<Integer, String> srcOf = new java.util.concurrent.ConcurrentHashMap<>();
    /** This chapter's sentences heard so far, and where each one's sound came from (for "Which voice?"). */
    private final java.util.Map<Integer, String> heardSrc = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile String chapterStart = "";
    private volatile int chapterFirstFor = -1;
    /** The chapter reading went on to by itself at the end of the one before, and how many of its sentences were ready. */
    private volatile Chapter turnedTo;
    private volatile int turnedPre;

    /**
     * "Which voice?": what's reading this chapter, in words. The sentence being heard, every voice this chapter's sentences
     * have come from so far (the PC's recording, made ahead on the phone, the phone's Kokoro, the PC, Gemini), how long
     * it took to start, and the settings that choose the voice.
     */
    String voiceReport() {
        Chapter ch = chapter;
        StringBuilder b = new StringBuilder();
        if (ch == null) return "Nothing is open. Open a chapter and press play.";
        b.append(ch.title == null || ch.title.isEmpty() ? "This chapter" : ch.title).append("\n\n");
        int i = heardIdx;
        String now = i >= 0 ? srcOf.get(i) : null;
        b.append("Now: ").append(now != null ? now : playing ? "getting the first sentence ready…" : "not reading yet").append("\n");
        java.util.LinkedHashMap<String, Integer> n = new java.util.LinkedHashMap<>();
        for (String v : new java.util.TreeMap<>(heardSrc).values()) n.merge(v.startsWith("Gemini") ? "Gemini (online)" : v, 1, Integer::sum);
        if (!n.isEmpty()) {
            b.append("\nThis chapter so far:\n");
            for (java.util.Map.Entry<String, Integer> e : n.entrySet())
                b.append("• ").append(e.getKey()).append(" — ").append(e.getValue()).append(e.getValue() == 1 ? " sentence" : " sentences").append("\n");
        }
        String rec = BookAudio.describe(this, ch, sid);
        if (rec != null) b.append("\nRecording: ").append(rec).append("\n");
        else if (BookPages.isBook(ch.url)) b.append("\nNo recording of this chapter is on this phone: it's read live.\n");
        if (!chapterStart.isEmpty()) b.append("\nStart: ").append(chapterStart)
            .append(ch == turnedTo ? "; " + turnedPre + (turnedPre == 1 ? " sentence was" : " sentences were") + " made ahead" : "").append(".\n");
        b.append("\nSettings: ");
        if (cloudOn() && !"kindle".equals(ch.site)) b.append("Gemini (online) reads web chapters. ");
        PcLink l = voice.pcLink();
        String pcv = prefs.getString("pcVoice", "");
        PcPick.Pc on = l == null ? null : voice.picker().current();
        java.util.List<PcPick.Pc> pcs = voice.pcs();
        if (l != null) b.append("your PC's voice (").append(prefs.getString("pcEngine", "natural")).append(pcv.isEmpty() ? "" : ", your recorded voice").append(")")
            .append(on == null ? (pcs.size() > 1 ? " — no PC is reachable just now, so the phone reads" : " — not reachable just now, so the phone reads")
                : pcs.size() > 1 ? " — " + on.label() + " is reading" + (on.fp.equals(pcs.get(0).fp) ? "" : ", with Kokoro, as " + pcs.get(0).label() + " isn't there") : "").append("; ");
        b.append("voice ").append(Voice.name(sid)).append(String.format(java.util.Locale.US, ", speed %.2fx", speed));
        if (twoVoices()) b.append(", what characters say in ").append(Voice.name(dialogueVoice(sid)));
        b.append(".");
        return b.toString();
    }

    /** How far into its recording each queued Gemini sentence's sound starts after its own start (samples; after a move by hand). */
    private final java.util.Map<Integer, Long> clipOffset = new java.util.concurrent.ConcurrentHashMap<>();

    void trail(String what) {
        long t = trailFrom == 0 ? 0 : System.currentTimeMillis() - trailFrom;
        String line = String.format(java.util.Locale.US, "%d:%04.1f  %s", t / 60000, (t % 60000) / 1000.0, what);
        synchronized (trailHead) {
            if (trailHead.size() < 45) trailHead.add(line);
            else { trailTail.add(line); while (trailTail.size() > 60) trailTail.poll(); }
        }
        Log.i("LoudbookTest", "trail: " + what);
    }

    private void trailStart(String what) {
        synchronized (trailHead) { trailHead.clear(); trailTail.clear(); }
        trailFrom = System.currentTimeMillis();
        trailHeard = -1;
        trail(what);
    }

    String trailText() {
        synchronized (trailHead) {
            StringBuilder sb = new StringBuilder(String.join("\n", trailHead));
            if (!trailTail.isEmpty()) sb.append("\n  ...\n").append(String.join("\n", trailTail));
            return sb.toString();
        }
    }

    private static String clip40(String t) { t = t.trim(); return t.length() > 40 ? t.substring(0, 40) + "..." : t; }

    /** Whether the voice now is Gemini's, on a web chapter (the highlight can be moved by hand). */
    boolean geminiNow() {
        Chapter ch = chapter;
        int i = heardIdx;
        String src = i < 0 ? null : srcOf.get(i);
        return playing && ch != null && geminiReads(ch) && src != null && src.startsWith("Gemini");
    }

    /** A sentence to start at, part way in (samples), after the highlight was moved by hand. */
    private volatile int offsetIdx = -1;
    private volatile long offsetSamples;

    /**
     * The highlight is out of step with Gemini's voice: by = +1, the voice is really a sentence
     * further on than the highlight; -1, a sentence back. The recording is re-cut there to match
     * (and kept so), and reading carries on from the same place in the audio with the highlight
     * on the right sentence. With any other voice it's just a sentence on or back.
     */
    void nudge(int by) {
        Chapter ch = chapter;
        GeminiBook b = book;
        AudioTrack t = track;
        int i = heardIdx;
        if (ch == null) return;
        if (i < 0) i = pos;
        int j = Math.max(0, Math.min(ch.size() - 1, i + by));
        if (j == i) return;
        if (b == null || t == null || !geminiNow() || !b.has(i) || !b.has(j)) {
            trail("you moved the highlight " + (by > 0 ? "on" : "back") + " from sentence " + i + " (not Gemini's recording: just a sentence " + (by > 0 ? "on" : "back") + ")");
            seek(j);
            return;
        }
        long head = t.getPlaybackHeadPosition() & 0xffffffffL;
        long into = Math.max(0, head - heardStart);
        long x = b.startOf(i) + into + clipOffset.getOrDefault(i, 0L);
        final int fi = i, fj = j;
        trail(String.format(java.util.Locale.US, "you moved the highlight %s: from sentence %d, %.1f s into it (%.1f s into Gemini's recording; was: %s)",
            by > 0 ? "on" : "back", i, into / 24000.0, x / 24000.0, b.describe(i)));
        waiters.submit(() -> {
            long ns;
            try { ns = b.resync(fi, fj, x); } catch (Throwable e) { Log.w(TAG, "resync", e); ns = -1; }
            final long start = ns;
            main.post(() -> {
                if (chapter != ch) return;
                synchronized (clips) {
                    int from = Math.min(fi, fj);
                    clips.entrySet().removeIf(e -> { if (e.getKey() >= from) { e.getValue().cancel(false); return true; } return false; });
                }
                if (start >= 0 && x > start) { offsetIdx = fj; offsetSamples = x - start; }
                trail("  now: sentence " + fj + " " + b.describe(fj) + (start >= 0 ? String.format(java.util.Locale.US, "; reading on from %.1f s into it", Math.max(0, x - start) / 24000.0) : " (couldn't re-cut: reading from its start)"));
                seek(fj);
            });
            return null;
        });
    }

    void saveProgress() {
        Chapter ch = chapter;
        if (ch == null || "kindle".equals(ch.site) || "text".equals(ch.site)) return;   // Kindle keeps its own place; shared text has none
        prefs.edit().putInt("pos:" + ch.url, pos).putString("posText:" + ch.url, Chapter.spotText(ch.chunks, pos)).putString("gemTrail", trailText())
            .putString("lastUrl", ch.url).putString("lastTitle", ch.title).putString("lastFiction", ch.fiction)
            .putInt("lastPct", ch.size() > 0 ? Math.round(100f * pos / ch.size()) : 0).apply();
        shelve(ch, pos);
    }

    /** "Your stories" on the start page: each story read lately, where you got to (newest first, eight at most). */
    private void shelve(Chapter ch, int at) {
        if (ch.fiction == null || ch.fiction.trim().isEmpty()) return;
        synchronized (NewChapters.SHELF) { try {
            org.json.JSONArray old = new org.json.JSONArray(prefs.getString("shelf", "[]")), now = new org.json.JSONArray();
            boolean caught = false;                       // (still caught up if it's the same, latest, chapter)
            String newUrl = null;                         // (and a new chapter found after it is still new)
            for (int i = 0; i < old.length(); i++) if (old.getJSONObject(i).optString("url").equals(ch.url)) {
                caught = old.getJSONObject(i).optBoolean("caughtUp");
                newUrl = old.getJSONObject(i).optString("newUrl", null);
            }
            org.json.JSONObject entry = new org.json.JSONObject().put("fiction", ch.fiction).put("title", ch.title).put("url", ch.url).put("site", ch.site)
                .put("pct", ch.size() > 0 ? Math.round(100f * at / ch.size()) : 0).put("at", System.currentTimeMillis()).put("caughtUp", caught);
            if (newUrl != null && !newUrl.isEmpty()) entry.put("newUrl", newUrl);
            now.put(entry);
            for (int i = 0; i < old.length() && now.length() < 8; i++) {
                org.json.JSONObject o = old.getJSONObject(i);
                if (!(o.optString("fiction").equals(ch.fiction) && o.optString("site").equals(ch.site))) now.put(o);
            }
            prefs.edit().putString("shelf", now.toString()).apply();
        } catch (Exception e) { Log.w(TAG, "shelf", e); } }
    }
    int savedPos(String url) { return prefs.getInt("pos:" + url, 0); }
    /** The place saved under url, found again in ch as it is now (Chapter.relocate: the chapter may be cut differently). */
    int savedPos(String url, Chapter ch) {
        int at = savedPos(url);
        if (ch == null || "kindle".equals(ch.site)) return at;
        int to = Chapter.relocate(ch.chunks, at, prefs.getString("posText:" + url, ""));
        if (to != at) Log.i("Loudbook", "saved place " + at + " is sentence " + to + " now (" + url + ")");
        return to;
    }

    static void start(Context c) { c.startService(new Intent(c, ReaderService.class)); }
}
