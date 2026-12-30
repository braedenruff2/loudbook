package android.os;
/** Just enough of Android's SystemClock to run the voice code on a desktop JVM (tests). */
public class SystemClock { public static long elapsedRealtime() { return System.nanoTime() / 1_000_000; } }
