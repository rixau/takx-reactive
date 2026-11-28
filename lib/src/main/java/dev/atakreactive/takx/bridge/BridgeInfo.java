package dev.atakreactive.takx.bridge;

/**
 * Build-time identity of this bridge: its version (from version.txt) and the TAKX version it compiles against.
 * <p>
 * Read reflectively from the generated {@code BridgeBuildInfo}, not referenced directly: sources compiled into
 * another build without lib/build.gradle's generate step then report {@code "unknown"}, which the SDK and the
 * runtime's version checks skip, instead of failing to compile or reporting a made-up version (atak-reactive's
 * {@code BridgeInfo}, PR rixau/atak-reactive#9). Never a literal: a hard-coded version is the bug atak-reactive
 * shipped through 0.2.0.
 * <p>
 * {@code java -cp takx-bridge.jar dev.atakreactive.takx.bridge.BridgeInfo} prints what the built jar reports
 * (CI checks it against version.txt).
 */
public final class BridgeInfo
{
    /** What a build without stamped values reports. */
    public static final String UNKNOWN = "unknown";
    static final String BUILD_INFO_CLASS = "dev.atakreactive.takx.bridge.BridgeBuildInfo";

    /** This bridge's version, from version.txt, or {@code "unknown"}. */
    public static final String VERSION = read(BUILD_INFO_CLASS, "VERSION");
    /** The TAKX version this bridge was compiled against (e.g. {@code 5.8.0}), or {@code "unknown"}. */
    public static final String TAKX_VERSION = read(BUILD_INFO_CLASS, "TAKX_VERSION");

    private BridgeInfo()
    {
    }

    static String read(String className, String field)
    {
        try
        {
            final Class<?> c = Class.forName(className, true, BridgeInfo.class.getClassLoader());
            final java.lang.reflect.Field f = c.getDeclaredField(field);
            f.setAccessible(true);
            final Object v = f.get(null);
            if (v instanceof String s && !s.isBlank()) return s;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException ignored)
        {
            // A build from source without the generated class.
        }
        return UNKNOWN;
    }

    /** Prints {@code bridge=<version>} and {@code takx=<version>}. */
    public static void main(String[] args)
    {
        System.out.println("bridge=" + VERSION);
        System.out.println("takx=" + TAKX_VERSION);
    }
}
