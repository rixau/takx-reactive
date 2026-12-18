package dev.atakreactive.takx.javafx;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs a test class's main in a fresh JVM (JavaFX and the host's setup are once per JVM) and returns its output. */
final class ChildJvm
{
    private ChildJvm()
    {
    }

    static String run(Class<?> main, List<String> jvmArgs, String... args) throws IOException, InterruptedException
    {
        final Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        final List<String> cmd = new ArrayList<>(List.of(java.toString(), "-Xmx256m", "-cp",
                System.getProperty("java.class.path"), "-Duser.home=" + System.getProperty("user.home")));
        cmd.addAll(jvmArgs);
        cmd.add(main.getName());
        cmd.addAll(List.of(args));
        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final boolean done = p.waitFor(60, TimeUnit.SECONDS);
        if (!done) p.destroyForcibly();
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(done, "child JVM did not finish: " + out);
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    /** Ends a child JVM at once (JavaFX's threads would otherwise keep it alive). */
    static void exit(StringBuilder out)
    {
        System.err.flush();
        System.out.print(out);
        System.out.flush();
        Runtime.getRuntime().halt(0);
    }
}
