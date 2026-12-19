package dev.atakreactive.takx.gradle;

import java.io.File;
import java.io.IOException;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.gradle.api.GradleException;
import org.gradle.api.Transformer;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedArtifactResult;

/**
 * The runtime and bridge a plugin bundles (#303, #298): which artifacts, which versions, and what their manifests say.
 * In the 0.3 model each plugin carries both, relocated ({@link Relocator}), so the bridge/runtime version handshake
 * becomes a build-time check here.
 */
final class Bundle
{
    static final String GROUP = "dev.atakreactive";
    static final String BRIDGE = "takx-bridge";
    static final String RUNTIME = "takx-runtime";
    static final String RUNTIME_DEV = "takx-runtime-dev";
    /** The JavaFX host's Maven artifact: installed in TAKX, never in a plugin. */
    static final String HOST = "takx-javafx";
    /** The first takx-reactive line whose runtime a plugin bundles. */
    static final String MIN_VERSION = "0.3.0";
    /**
     * The runtime's manifest key for the lowest JavaFX host API level it needs (#304), stamped on the plugin jar too.
     * Spelled like the host's own keys (TAKX-Reactive-JavaFX-Api-Level, the level it provides, #301); manifest
     * keys are read case-insensitively, so a runtime stamped "TAKX-Reactive-JavaFx-Api" is read the same.
     */
    static final String JAVAFX_API = "TAKX-Reactive-JavaFX-Api";
    /** Until the runtime says otherwise (#304): the host's first API level. */
    static final int DEFAULT_JAVAFX_API = 1;

    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)(?:\\.(\\d+))?([-+.].*)?");

    private Bundle()
    {
    }

    /** {@code major.minor.patch} of a version, or null if it isn't one; a suffix ({@code -rc.1}) is ignored. */
    static int[] numbers(String v)
    {
        Matcher m = VERSION.matcher(v == null ? "" : v.trim());
        if (!m.matches()) return null;
        return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
            m.group(3) == null ? 0 : Integer.parseInt(m.group(3))};
    }

    /** Refuses a takx-reactive line older than {@link #MIN_VERSION}: its runtime is a shared plugin, not a library. */
    static String checkVersion(String v)
    {
        int[] n = numbers(v);
        if (n == null) {
            throw new GradleException("takxReactive.version must be a version like " + MIN_VERSION + ", got \"" + v + "\"");
        }
        int[] min = numbers(MIN_VERSION);
        for (int i = 0; i < 3; i++) {
            if (n[i] != min[i]) {
                if (n[i] < min[i]) {
                    throw new GradleException("takxReactive.version " + v + " is older than " + MIN_VERSION + ": this "
                        + "Gradle plugin bundles the runtime and the bridge into the plugin jar, which needs takx-reactive "
                        + MIN_VERSION + " or later. Set takxReactive.version to " + PluginBuildInfo.VERSION + " (or leave it "
                        + "unset), or build with the Gradle plugin of the older line.");
                }
                break;
            }
        }
        return v;
    }

    /** The runtime artifact for this build: the dev build for a dev jar, else the release build. */
    static String runtimeArtifact(boolean devJar)
    {
        return devJar ? RUNTIME_DEV : RUNTIME;
    }

    static String moduleName(ComponentIdentifier id)
    {
        return id instanceof ModuleComponentIdentifier && GROUP.equals(((ModuleComponentIdentifier) id).getGroup())
            ? ((ModuleComponentIdentifier) id).getModule() : null;
    }

    /**
     * A resolved artifact as the jar task's actions keep it: plain values, which the configuration cache can store
     * ({@link ResolvedArtifactResult} it cannot).
     */
    static final class Part implements Serializable
    {
        private static final long serialVersionUID = 1L;
        /** The dev.atakreactive module name, or null for anything else. */
        final String name;
        final File file;
        final String version;
        /** How Gradle names the component, for messages. */
        final String display;

        Part(String name, File file, String version, String display)
        {
            this.name = name;
            this.file = file;
            this.version = version;
            this.display = display;
        }
    }

    /** Resolved artifacts as {@link Part}s. */
    static final class ToParts implements Transformer<List<Part>, Set<ResolvedArtifactResult>>
    {
        @Override
        public List<Part> transform(Set<ResolvedArtifactResult> artifacts)
        {
            List<Part> parts = new ArrayList<>();
            for (ResolvedArtifactResult a : artifacts) {
                ComponentIdentifier id = a.getId().getComponentIdentifier();
                String version = id instanceof ModuleComponentIdentifier ? ((ModuleComponentIdentifier) id).getVersion()
                    : null;
                parts.add(new Part(moduleName(id), a.getFile(), version, id.getDisplayName()));
            }
            return parts;
        }
    }

    /** The bundled runtime and bridge, checked: exactly one of each, the same version, and that version {@code wanted}. */
    static final class Resolved
    {
        final Part runtime;
        final Part bridge;

        private Resolved(Part runtime, Part bridge)
        {
            this.runtime = runtime;
            this.bridge = bridge;
        }

        static Resolved of(List<Part> artifacts, boolean devJar, String wanted)
        {
            String runtimeName = runtimeArtifact(devJar);
            List<Part> runtimes = new ArrayList<>();
            List<Part> bridges = new ArrayList<>();
            List<String> other = new ArrayList<>();
            for (Part a : artifacts) {
                // Not a module (a project or a file substituted for it): its manifest's version.
                String version = a.version != null ? a.version : manifest(a.file, "Implementation-Version");
                Part p = new Part(a.name, a.file, version, a.display);
                if (runtimeName.equals(a.name)) runtimes.add(p);
                else if (BRIDGE.equals(a.name)) bridges.add(p);
                else other.add(a.display);
            }
            List<String> problems = new ArrayList<>();
            if (runtimes.size() != 1) problems.add(runtimes.size() + " " + GROUP + ":" + runtimeName + " artifacts, expected one");
            if (bridges.size() != 1) problems.add(bridges.size() + " " + GROUP + ":" + BRIDGE + " artifacts, expected one");
            if (!other.isEmpty()) problems.add("artifacts that are neither: " + other);
            if (!problems.isEmpty()) {
                throw new GradleException("The takx-reactive runtime and bridge to bundle did not resolve to one of each: "
                    + String.join("; ", problems) + ".");
            }
            Part runtime = runtimes.get(0);
            Part bridge = bridges.get(0);
            if (runtime.version == null || !runtime.version.equals(bridge.version) || !runtime.version.equals(wanted)) {
                throw new GradleException("The takx-reactive runtime and bridge must be the same version, takxReactive.version "
                    + wanted + ": resolved " + runtime.name + " " + runtime.version + " and " + bridge.name + " "
                    + bridge.version + ". Something in the build (a constraint, a resolution rule, a substitution) changed "
                    + "one of them; set takxReactive.version instead.");
            }
            return new Resolved(runtime, bridge);
        }
    }

    /** A main attribute of a jar's manifest, or null (no manifest, or no such attribute). */
    static String manifest(File jar, String key)
    {
        try (JarFile j = new JarFile(jar)) {
            Manifest m = j.getManifest();
            String v = m == null ? null : m.getMainAttributes().getValue(key);
            return v == null ? null : v.trim();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + jar, e);
        }
    }

    /** The runtime's {@link #JAVAFX_API}, a positive whole number, else {@link #DEFAULT_JAVAFX_API}. */
    static String javaFxApi(File runtimeJar)
    {
        String v = manifest(runtimeJar, JAVAFX_API);
        if (v == null) return String.valueOf(DEFAULT_JAVAFX_API);
        if (!v.matches("[1-9][0-9]{0,8}")) {
            throw new GradleException(runtimeJar.getName() + " says " + JAVAFX_API + ": " + v + ", which is not a "
                + "positive whole number");
        }
        return v;
    }

    /** Refuses a runtime whose manifest says it is another build than the one asked for (release or dev). */
    static void checkRuntimeBuild(File runtimeJar, boolean devJar)
    {
        String stamp = manifest(runtimeJar, "TAKX-Reactive-Build");
        String want = devJar ? "dev" : "release";
        if (stamp != null && !stamp.equals(want)) {
            throw new GradleException(runtimeJar.getName() + " says TAKX-Reactive-Build: " + stamp + ", but this is a "
                + want + " jar" + (devJar ? "" : " (no -PtakxReactiveDevJar=true)") + ": a release jar must bundle the "
                + "release runtime, a dev jar the dev runtime.");
        }
    }
}
