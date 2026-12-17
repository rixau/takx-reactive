package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import javax.swing.SwingUtilities;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #187: a custom bridge's argument and return conversion, as the page sees it, is what 0.1's direct exposure gave
 * (WebKit calling the object itself). The golden file {@code conversion-golden.json} was recorded from 0.1's
 * {@code BridgeInjector} (the object set with {@code setMember}) before the proxy existed. Needs a display.
 */
class ConversionFxTest
{
    private static final Duration LOAD = Duration.ofSeconds(30);

    @Test
    void conversionMatchesDirectExposure() throws Exception
    {
        final TestBridge core = new TestBridge();
        final ReactivePanel p = onEdt(() -> ReactivePanel.builder("conv-test", ConversionFxTest.class)
                .webRoot("convweb").bridge(core).addBridge("conv", new ConversionBridge()).build());
        try
        {
            await(() -> core.events.stream().anyMatch(e -> e.startsWith("conv ")));
            final String json = core.events.stream().filter(e -> e.startsWith("conv ")).findFirst().orElseThrow()
                    .substring("conv ".length());
            // Float.toString(2^31) is "2.1474836E9" since JDK 19 (JDK-4511638) and "2.14748365E9" before: the same float.
            final String pretty = json.replace(",\"", ",\n\"").replace("Float:2.14748365E9", "Float:2.1474836E9");
            final Path out = Path.of("build", "takx-conversion-actual.json").toAbsolutePath();
            Files.writeString(out, pretty, StandardCharsets.UTF_8);
            final String golden;
            try (var in = ConversionFxTest.class.getResourceAsStream("conversion-golden.json"))
            {
                golden = in == null ? "<no golden>" : new String(in.readAllBytes(), StandardCharsets.UTF_8)
                        .replace("\r\n", "\n").strip(); // a Windows checkout may have CRLF
            }
            // The one deliberate difference: 0.1 gave the page a live java.lang.Character for a char result; the
            // proxy never hands the page a Java object, so it sends the character as a string (#187).
            final String expected = golden.replace("\"retChar\":\"object\"", "\"retChar\":\"string:A\"");
            assertEquals(expected, pretty.strip(), "page's view differs from 0.1's; actual written to " + out);
        } finally
        {
            onEdt(() -> {
                p.destroy();
                return null;
            });
        }
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(60, TimeUnit.SECONDS);
    }

    private static void await(BooleanSupplier condition) throws InterruptedException
    {
        final long deadline = System.nanoTime() + LOAD.toNanos();
        while (!condition.getAsBoolean())
        {
            if (System.nanoTime() > deadline) throw new AssertionError("timed out waiting for the page's report");
            Thread.sleep(20);
        }
    }
}
