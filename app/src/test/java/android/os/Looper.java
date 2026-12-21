package android.os;

/** The default null loopers preserve the plain JVM SDK stub behavior outside opt-in tests. */
public final class Looper {
    private static final ThreadLocal<Looper> active = new ThreadLocal<>();
    private final Thread thread;

    private Looper(Thread thread) { this.thread = thread; }

    public static void beginMainLooperTest() { active.set(new Looper(Thread.currentThread())); }
    public static void endMainLooperTest() { active.remove(); }
    public static Looper getMainLooper() { return active.get(); }
    public static Looper myLooper() { return active.get(); }
    public Thread getThread() { return thread; }
}
