package dev.atakreactive.takx.runtime;

import javafx.application.Platform;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** TakxPlugins refuses the real JavaFX thread, where synchronous bridge methods run (#229). */
class TakxPluginsFxTest
{
    @Test
    void everyMethodRefusesTheJavaFxThread() throws Exception
    {
        ReactiveRuntime.ensureInitialized();
        try
        {
            Platform.startup(() -> { });
        } catch (IllegalStateException alreadyStarted)
        {
            // another test started JavaFX in this JVM
        }
        final CompletableFuture<String> got = new CompletableFuture<>();
        Platform.runLater(() -> {
            final StringBuilder b = new StringBuilder();
            for (Runnable r : new Runnable[]{
                    () -> TakxPlugins.ownJar(TakxPluginsFxTest.class),
                    TakxPlugins::deployedJars,
                    () -> TakxPlugins.load(Path.of("plugins/x-1.0.jar"), Duration.ofSeconds(1))})
            {
                try
                {
                    r.run();
                    b.append("ran;");
                } catch (IllegalStateException e)
                {
                    b.append(e.getMessage().contains("JavaFX thread") ? "refused;" : "other:" + e.getMessage() + ";");
                } catch (RuntimeException e)
                {
                    b.append("other:").append(e).append(';');
                }
            }
            got.complete(b.toString());
        });
        final String r = got.get(30, TimeUnit.SECONDS);
        assertTrue(r.equals("refused;refused;refused;"), r);
    }
}
