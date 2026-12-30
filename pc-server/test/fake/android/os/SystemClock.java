package android.os;
/** For several.sh: the phone's clock, running faster so the waits between looks for a PC are short. */
public class SystemClock {
    public static int FASTER = 20;
    private static final long T0 = System.currentTimeMillis();
    public static long elapsedRealtime() { return 1_000_000 + (System.currentTimeMillis() - T0) * FASTER; }
}
