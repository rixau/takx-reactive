package dev.atakreactive.takx.gradle;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;

import org.gradle.api.GradleException;

/**
 * The TAKX jars a plugin compiles against: compile-only, supplied by TAKX at runtime, never bundled. Each is found from
 * its environment variable, then in {@code $TAKX_HOME}, then in the default TAKX folder ({@code /opt/TAKX}).
 */
final class TakxJars
{
    static final String TAKX_VERSION = PluginBuildInfo.TAKX_VERSION;
    static final String DEFAULT_TAKX_HOME = "/opt/TAKX";

    /** env var, path in a TAKX install. */
    private static final String[][] SPECS = {
        {"TAKX_PLATFORM_JAR", "load/platform-" + TAKX_VERSION + ".jar"},
        {"TAKX_KERNEL_ENGINE_JAR", "modules/gov/tak/kernel/main/takkernel-engine-9.11.5.jar"},
        {"TAKX_KERNEL_SHARED_JAR", "modules/gov/tak/kernel/main/takkernel-shared-9.11.5.jar"},
    };

    /** What TAKX 5.8.0 ships under its modules/ folder: compile-only for every plugin. */
    static final List<String> SHIPPED_DEPENDENCIES = List.of(
        "jakarta.inject:jakarta.inject-api:2.0.1",
        "jakarta.enterprise:jakarta.enterprise.cdi-api:4.0.1",
        "org.slf4j:slf4j-api:2.0.17");

    private TakxJars()
    {
    }

    /** {@code $TAKX_HOME}, then the default home, without blanks or repeats. */
    static List<String> homeCandidates(String takxHome, String defaultHome)
    {
        Set<String> homes = new LinkedHashSet<>();
        if (takxHome != null && !takxHome.isEmpty()) homes.add(takxHome);
        if (defaultHome != null && !defaultHome.isEmpty()) homes.add(defaultHome);
        return new ArrayList<>(homes);
    }

    static File find(String env, String path, String takxHome, String defaultHome)
    {
        String fromEnv = System.getenv(env);
        if (fromEnv != null && !fromEnv.isEmpty()) {
            File f = new File(fromEnv);
            if (!f.isFile()) throw new GradleException(env + "=" + fromEnv + " does not point at a file");
            return f;
        }
        List<File> candidates = homeCandidates(takxHome, defaultHome).stream()
            .map(h -> new File(h, path)).collect(Collectors.toList());
        for (File c : candidates) {
            if (c.isFile()) return c;
        }
        throw new GradleException("TAKX " + TAKX_VERSION + " jar " + path + " not found. Looked in $" + env + ", "
            + candidates.stream().map(File::toString).collect(Collectors.joining(", ")) + ". Install TAKX, set "
            + "TAKX_HOME to its folder, or point " + env + " at the jar.");
    }

    /** The compile jars, looked up once, when first asked for (so {@code ./gradlew tasks} works without them). */
    static final class Lookup implements Callable<List<File>>
    {
        private final String defaultHome;
        private transient List<File> resolved;

        Lookup(String defaultHome)
        {
            this.defaultHome = defaultHome;
        }

        @Override
        public synchronized List<File> call()
        {
            if (resolved == null) {
                String takxHome = System.getenv("TAKX_HOME");
                List<File> jars = new ArrayList<>();
                for (String[] spec : SPECS) jars.add(find(spec[0], spec[1], takxHome, defaultHome));
                resolved = jars;
            }
            return resolved;
        }
    }
}
