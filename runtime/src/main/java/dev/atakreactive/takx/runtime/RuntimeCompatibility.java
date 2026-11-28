package dev.atakreactive.takx.runtime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which app-plugin bridges this runtime accepts (docs/decisions/9-runtime-compatibility-rule.md).
 * <p>
 * Several app plugins share one runtime, and each bundles its own bridge ({@code lib/}), so their versions can
 * differ. The rule: a bridge is compatible when its major.minor equals the runtime's. Patch versions may differ
 * either way. {@code "unknown"} on either side (a build from source with no stamped version) skips the check.
 */
public final class RuntimeCompatibility
{
    /** What a build without a stamped version reports (as atak-reactive's bridge does). */
    public static final String UNKNOWN = "unknown";

    private static final Pattern VERSION = Pattern.compile("^(\\d+)\\.(\\d+)(?:\\.\\d+)?(?:[-+].*)?$");

    private RuntimeCompatibility()
    {
    }

    /** The outcome of a check. {@code problem} is null unless {@code status} is {@link Status#INCOMPATIBLE}. */
    public record Result(Status status, String bridgeVersion, String runtimeVersion, String problem)
    {
        public boolean compatible()
        {
            return status != Status.INCOMPATIBLE;
        }
    }

    public enum Status
    {
        /** Same major.minor. */
        COMPATIBLE,
        /** One side reports {@code unknown}: a source build, nothing to compare. */
        SKIPPED,
        /** Different major.minor, or a version that can't be read. */
        INCOMPATIBLE
    }

    /** Checks an app plugin's bridge version against a runtime version. Pure; any thread. */
    public static Result check(String bridgeVersion, String runtimeVersion)
    {
        final String b = bridgeVersion == null || bridgeVersion.isBlank() ? UNKNOWN : bridgeVersion.trim();
        final String r = runtimeVersion == null || runtimeVersion.isBlank() ? UNKNOWN : runtimeVersion.trim();
        if (UNKNOWN.equals(b) || UNKNOWN.equals(r)) return new Result(Status.SKIPPED, b, r, null);
        final String bl = line(b);
        final String rl = line(r);
        if (bl == null || rl == null)
        {
            return new Result(Status.INCOMPATIBLE, b, r, "can't read version " + (bl == null ? "'" + b + "' of the bridge"
                    : "'" + r + "' of the runtime") + " (expected major.minor.patch)");
        }
        if (bl.equals(rl)) return new Result(Status.COMPATIBLE, b, r, null);
        return new Result(Status.INCOMPATIBLE, b, r, "the plugin's takx-reactive bridge is " + b
                + " but the installed takx-reactive runtime is " + r + "; they must share the same major.minor ("
                + bl + ".x vs " + rl + ".x). Install plugin.takx-reactive-runtime " + bl
                + ".x, or rebuild the plugin against runtime " + r + ".");
    }

    /** Checks against this runtime's own version. */
    public static Result check(String bridgeVersion)
    {
        return check(bridgeVersion, ReactiveRuntime.version());
    }

    /** "major.minor", or null if {@code v} isn't a version. */
    static String line(String v)
    {
        final Matcher m = VERSION.matcher(v);
        return m.matches() ? Integer.parseInt(m.group(1)) + "." + Integer.parseInt(m.group(2)) : null;
    }
}
