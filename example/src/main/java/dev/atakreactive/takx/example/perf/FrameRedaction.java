package dev.atakreactive.takx.example.perf;

/**
 * Redacts stack frames before they are written to a results file (#389): the perf JSON and the checks' results are
 * public once committed, and TAKX's own frames name its internals (#140 had to redact them by hand).
 * <p>
 * An <b>allow-list</b>: a frame is kept only when its class is the JDK's, JavaFX's/WebKit's or this repo's; every other
 * frame becomes {@link #FRAME}. The same goes for the class loader and module names {@link StackTraceElement#toString}
 * puts in front of a kept frame, which can name the jar a class came from. No other code's names appear here.
 * <p>
 * {@code javax.*}, {@code sun.*} and {@code com.sun.*} (other than JavaFX's and WebKit's packages, which may be loaded
 * from a plugin's own jars, outside any module) are the JDK's only when the frame is in a JDK module: a jar on the class
 * path can use those package names too.
 */
public final class FrameRedaction
{
    /** What a redacted frame reads as, in the form #140 used for 0.1.0's files. */
    public static final String FRAME = "[a TAKX frame, redacted by #140]";
    /** What a redacted class loader or module name reads as. */
    public static final String LOADER = "[a TAKX loader, redacted by #140]";
    public static final String MODULE = "[a TAKX module, redacted by #140]";
    /** What a lock whose class is redacted reads as. */
    public static final String LOCK = "[a TAKX lock, redacted by #140]";
    /** What a dynamic proxy's method reads as: it is the proxied interface's method, which can be anyone's (#389). */
    public static final String PROXY_METHOD = "[a proxied method, redacted by #140]";
    /** What a thread name outside {@link #allowedThread} reads as: a thread can be named after anything (#389). */
    public static final String THREAD = "[a TAKX thread, redacted by #140]";

    /**
     * Thread names the JDK, AWT/Swing and JavaFX give their threads, the JDK's defaults, and this repo's own
     * ({@code takx-reactive-...}).
     */
    private static final java.util.regex.Pattern THREADS = java.util.regex.Pattern.compile(String.join("|",
            "main", "Reference Handler", "Finalizer", "Signal Dispatcher", "Common-Cleaner", "Attach Listener",
            "Notification Thread", "DestroyJavaVM", "Thread-\\d+", "pool-\\d+-thread-\\d+",
            "ForkJoinPool\\.commonPool-worker-\\d+", "ForkJoinPool-\\d+-worker-\\d+", "process reaper",
            "AWT-EventQueue-\\d+", "AWT-Shutdown", "AWT-XAWT", "AWT-Windows", "AWT-AppKit", "Java2D Disposer",
            "Java2D Queue Flusher", "TimerQueue", "Image Fetcher \\d+", "Swing-Shell",
            "JavaFX Application Thread", "JavaFX-Launcher", "QuantumRenderer-\\d+", "InvokeLaterDispatcher",
            "Prism Font Disposer", "Disposer", "JFXMedia Player EventQueueThread",
            "takx-reactive-[A-Za-z0-9-]+"));

    private static final String[] ALWAYS = {"java.", "jdk.", "javafx.", "com.sun.javafx.", "com.sun.webkit.",
            "com.sun.glass.", "com.sun.prism.", "com.sun.scenario.", "com.sun.marlin.", "com.sun.pisces.",
            "com.sun.openpisces.", "com.sun.media.jfxmedia.", "com.sun.media.jfxmediaimpl.", "dev.atakreactive."};
    private static final String[] IN_JDK_MODULE = {"javax.", "sun.", "com.sun."};
    private static final String REPO = "takx-reactive";

    private FrameRedaction()
    {
    }

    /** Whether a frame of {@code className}, in module {@code moduleName} (null: none), may be written as it is. */
    public static boolean allowed(String className, String moduleName)
    {
        if (className == null) return false;
        for (String p : ALWAYS) if (className.startsWith(p)) return true;
        if (!jdkModule(moduleName)) return false;
        for (String p : IN_JDK_MODULE) if (className.startsWith(p)) return true;
        return false;
    }

    public static boolean allowed(StackTraceElement e)
    {
        return allowed(e.getClassName(), e.getModuleName());
    }

    /** A JDK or JavaFX module (named modules only; a jar's automatic module could be named anything else). */
    static boolean jdkModule(String moduleName)
    {
        return moduleName != null && (moduleName.startsWith("java.") || moduleName.startsWith("jdk.")
                || moduleName.startsWith("javafx."));
    }

    /** The JDK's built-in loaders, and loaders of this repo's own plugins (e.g. {@code private-plugin.takx-reactive-...}). */
    static boolean allowedLoader(String loader)
    {
        if (loader.equals("app") || loader.equals("platform")) return true;
        final int dot = loader.indexOf('.');
        return loader.substring(dot + 1).startsWith(REPO);
    }

    /** {@code thread} if it is a JDK, AWT, JavaFX or takx-reactive thread name, else {@link #THREAD}. */
    public static String thread(String thread)
    {
        if (thread == null) return null;
        return THREADS.matcher(thread).matches() ? thread : THREAD;
    }

    /**
     * A dynamic proxy's class ({@code jdk.proxyN.$ProxyM}, or {@code $ProxyM} in any package): its methods are those of
     * the interfaces it implements.
     */
    static boolean proxy(StackTraceElement e)
    {
        final String c = e.getClassName();
        final String m = e.getModuleName();
        return c.startsWith("jdk.proxy") || c.substring(c.lastIndexOf('.') + 1).startsWith("$Proxy")
                || (m != null && m.startsWith("jdk.proxy"));
    }

    /** {@code e}'s method name, or {@link #PROXY_METHOD} for a dynamic proxy's. */
    public static String method(StackTraceElement e)
    {
        return proxy(e) ? PROXY_METHOD : e.getMethodName();
    }

    /** {@code e} as {@link StackTraceElement#toString} writes it, or {@link #FRAME}, with loader and module redacted. */
    public static String frame(StackTraceElement e)
    {
        if (!allowed(e)) return FRAME;
        final String s = e.toString();
        final String tail = e.getClassName() + "." + e.getMethodName() + "(";
        final int at = s.indexOf(tail);
        final String head = e.getClassName() + "." + method(e) + "(";
        // Not in the form expected: the frame without any prefix.
        if (at < 0) return head + location(e) + ")";
        String prefix = s.substring(0, at);
        final StringBuilder b = new StringBuilder();
        final String loader = e.getClassLoaderName();
        if (loader != null && prefix.startsWith(loader + "/"))
        {
            b.append(allowedLoader(loader) ? loader : LOADER).append('/');
            prefix = prefix.substring(loader.length() + 1);
        }
        if (prefix.equals("/")) b.append('/');
        else if (!prefix.isEmpty())
        {
            final String m = e.getModuleName();
            b.append(m != null && jdkModule(m) && prefix.endsWith("/") ? prefix : MODULE + "/");
        }
        return b.append(head).append(s, at + tail.length(), s.length()).toString();
    }

    private static String location(StackTraceElement e)
    {
        if (e.isNativeMethod()) return "Native Method";
        if (e.getFileName() == null) return "Unknown Source";
        return e.getLineNumber() >= 0 ? e.getFileName() + ":" + e.getLineNumber() : e.getFileName();
    }

    /**
     * A lock as {@link java.lang.management.ThreadInfo#getLockName} names it ({@code <class>@<hash>}), or
     * {@link #LOCK} when its class isn't allowed. Lock classes carry no module, so only the always-allowed packages and
     * JDK classes the JDK alone can define ({@code java.*}, {@code jdk.*}) are kept.
     */
    public static String lock(String lockName)
    {
        if (lockName == null) return null;
        final int at = lockName.indexOf('@');
        String cls = at < 0 ? lockName : lockName.substring(0, at);
        while (cls.startsWith("[")) cls = cls.substring(1);
        if (cls.startsWith("L") && cls.endsWith(";")) cls = cls.substring(1, cls.length() - 1);
        if (cls.length() == 1) return lockName; // a primitive array
        return allowed(cls, null) ? lockName : LOCK;
    }

    /** The top {@code n} frames of {@code stack}, redacted, joined with {@code " < "}. */
    public static String top(StackTraceElement[] stack, int n)
    {
        final StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(n, stack.length); i++) b.append(i == 0 ? "" : " < ").append(frame(stack[i]));
        return b.toString();
    }
}
