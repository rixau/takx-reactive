package dev.atakreactive.takx.runtime;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A plugin class loader that carries a takx-reactive bridge jar of a given version (#188): the real class name
 * {@code dev.atakreactive.takx.bridge.BridgeInfo} with {@code VERSION}, and an anchor class {@code fake.Anchor} for
 * {@link ReactivePanel#builder}, compiled at test time into {@code dir}. The runtime's own test class path has no
 * bridge jar (lib/ depends on runtime/, not the reverse), so this is the only way a test sees one.
 */
final class BridgeJarFixture
{
    static final String ANCHOR = "fake.Anchor";

    private BridgeJarFixture()
    {
    }

    /** A loader (parent: the test's) whose bridge jar reports {@code version}. */
    static URLClassLoader loaderWithBridgeJar(Path dir, String version) throws Exception
    {
        final JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        assumeTrue(javac != null, "no system Java compiler (a JRE, not a JDK)");
        final Path info = dir.resolve("src/dev/atakreactive/takx/bridge/BridgeInfo.java");
        final Path anchor = dir.resolve("src/fake/Anchor.java");
        Files.createDirectories(info.getParent());
        Files.createDirectories(anchor.getParent());
        Files.writeString(info, "package dev.atakreactive.takx.bridge;\npublic final class BridgeInfo {\n"
                + "    public static final String VERSION = \"" + version + "\";\n    private BridgeInfo() {}\n}\n");
        Files.writeString(anchor, "package fake;\npublic class Anchor {}\n");
        final Path out = Files.createDirectories(dir.resolve("classes"));
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int rc = javac.run(null, null, err, "-d", out.toString(), info.toString(), anchor.toString());
        if (rc != 0) throw new IllegalStateException("javac failed: " + err.toString(StandardCharsets.UTF_8));
        return new URLClassLoader(new URL[]{out.toUri().toURL()}, BridgeJarFixture.class.getClassLoader());
    }
}
