package android.os;

/** The default null loopers preserve the plain JVM SDK stub behavior outside opt-in tests. */
public final class Looper {
    private static final ThreadLocal<Looper> active = new ThreadLocal<>();
    private static volatile Looper main;
    private final Thread thread;

    private Looper(Thread thread) { this.thread = thread; }

    public static void beginMainLooperTest() { main = new Looper(Thread.currentThread()); active.set(main); }
    public static void endMainLooperTest() { active.remove(); main = null; }
    public static Looper getMainLooper() { return main; }
    public static Looper myLooper() { return active.get(); }
    public Thread getThread() { return thread; }
}
