package dev.atakreactive.takx.probe;

import gov.takx.api.configuration.IProgramEnvironment;
import gov.takx.api.coordinatesystem.RaptorLocation;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.pointdropper.IPointDropperService;
import gov.takx.api.pointdropper.PointDropperConfiguration;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Probe plugin used to test scripts/takx-session.sh itself. It implements the headless results channel
 * (see scripts/README.md): when TAKX_REACTIVE_RESULTS_DIR is set it runs the check set named by
 * TAKX_REACTIVE_CHECKS and writes {@code <results dir>/takx-probe.json} (temp file + rename).
 * With no variable set it only logs that it started.
 * <p>
 * Check sets: {@code pass} (default), {@code fail} (adds one failing check), {@code hang} (never writes results),
 * {@code fail-run2} and {@code hang-run2} (like {@code fail} and {@code hang}, but only from the second TAKX run of
 * a {@code --runs} session on).
 * <p>
 * A session's later runs ({@code TAKX_REACTIVE_RUN} > 1) reuse the first run's ProjectData, so there the map must
 * still hold the marker the first run dropped ({@code map-kept-across-restart}) instead of starting clean.
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = ProbeAppPlugin.FAMILY,
                type = ProbeAppPlugin.TYPE,
                version = ProbeAppPlugin.VERSION,
                iconPath = "icons/probe.png",
                minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(
                name = "takx-reactive session probe",
                description = "Tests scripts/takx-session.sh",
                longDescription = "Writes headless check results for the takx-reactive session script."))
public class ProbeAppPlugin extends AAppPlugin
{
    static final String FAMILY = "dev.atakreactive.takx.probe";
    static final String TYPE = "Session Probe";
    static final String VERSION = "0.1.0";
    static final String ID = "takx-probe";
    static final String MARKER = "takx-probe-marker";

    private static final Logger log = LoggerFactory.getLogger("takx-probe");

    private final IMapObjectManager mapObjectManager;
    private final IPointDropperService pointDropperService;
    private final IProgramEnvironment programEnvironment;

    @Inject
    public ProbeAppPlugin(IMapObjectManager mapObjectManager, IPointDropperService pointDropperService,
                          IProgramEnvironment programEnvironment)
    {
        this.mapObjectManager = mapObjectManager;
        this.pointDropperService = pointDropperService;
        this.programEnvironment = programEnvironment;
    }

    @Override
    public void start()
    {
        final String dir = System.getenv("TAKX_REACTIVE_RESULTS_DIR");
        final String set = System.getenv().getOrDefault("TAKX_REACTIVE_CHECKS", "pass");
        final int run = run();
        log.info("[takx-probe] started on {} (results dir: {}, checks: {}, run {})", Thread.currentThread().getName(), dir,
                set, run);
        if (dir == null || dir.isEmpty())
        {
            return; // interactive: nothing to report
        }
        if ("hang".equals(set) || ("hang-run2".equals(set) && run >= 2))
        {
            log.info("[takx-probe] check set 'hang': not writing results");
            return;
        }
        final Thread t = new Thread(() -> runChecks(Path.of(dir), set, run), "takx-probe-checks");
        t.setDaemon(true);
        t.start();
    }

    @Override
    public void stop()
    {
        log.info("[takx-probe] stop()");
    }

    @Override
    public void shutdown()
    {
        log.info("[takx-probe] shutdown()");
    }

    private record Check(String id, String status, String detail, long ms) { }

    private interface Body
    {
        String run() throws Exception; // returns detail; throws AssertionError for "fail"
    }

    private static Check check(String id, Body body)
    {
        final long t0 = System.nanoTime();
        String status;
        String detail;
        try
        {
            detail = body.run();
            status = "pass";
        } catch (Throwable e)
        {
            status = "fail";
            detail = String.valueOf(e.getMessage() != null ? e.getMessage() : e);
        }
        return new Check(id, status, detail, (System.nanoTime() - t0) / 1_000_000);
    }

    private static <T> T onEdt(Callable<T> c) throws Exception
    {
        final FutureTask<T> task = new FutureTask<>(c);
        SwingUtilities.invokeLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private long countMarkers()
    {
        return mapObjectManager.getMapObjects().stream()
                .map(IMapObject::getName)
                .filter(n -> n != null && n.startsWith(MARKER))
                .count();
    }

    /** TAKX_REACTIVE_RUN, 1 when unset or not a number. */
    private static int run()
    {
        try
        {
            return Integer.parseInt(System.getenv().getOrDefault("TAKX_REACTIVE_RUN", "1"));
        } catch (NumberFormatException e)
        {
            return 1;
        }
    }

    private void runChecks(Path dir, String set, int run)
    {
        final String startedAt = Instant.now().toString();
        final List<Check> checks = new ArrayList<>();
        checks.add(check("edt-round-trip", () -> onEdt(() -> "EDT=" + Thread.currentThread().getName())));
        checks.add(check("session-run", () -> "run " + run + "/" + System.getenv().getOrDefault("TAKX_REACTIVE_RUNS", "1")
                + ", ProjectData " + programEnvironment.getProjectDataDirectory()));
        if (run == 1)
        {
            // Map state must not leak between sessions: a marker dropped by an earlier session must be gone.
            checks.add(check("map-starts-clean", () -> {
                final long n = onEdt(this::countMarkers);
                if (n != 0) throw new AssertionError(n + " '" + MARKER + "' marker(s) left over from an earlier session");
                return "no leftover markers";
            }));
        } else
        {
            // A later run of the same session restarts TAKX on the same ProjectData: run 1's marker is still there.
            checks.add(check("map-kept-across-restart", () -> {
                final long n = onEdt(this::countMarkers);
                if (n < 1) throw new AssertionError("no '" + MARKER + "' marker from the session's earlier run(s)");
                return n + " marker(s) from the earlier run(s) still on the map";
            }));
        }
        checks.add(check("map-drop-marker", () -> {
            final IMapObject mo = onEdt(() -> pointDropperService.dropPoint(
                    PointDropperConfiguration.builder("a-f-G-U-C").nameGenerator(() -> MARKER).build(),
                    new RaptorLocation(42.0, -85.0)));
            final long n = onEdt(this::countMarkers);
            if (n < 1) throw new AssertionError("dropped marker not found on the map");
            return "dropped " + mo.getName() + " (" + mo.getUid() + ")";
        }));
        if ("fail".equals(set) || ("fail-run2".equals(set) && run >= 2))
        {
            checks.add(check("deliberate-failure", () -> {
                throw new AssertionError("check set 'fail' always fails this check");
            }));
        }
        write(dir, startedAt, checks);
    }

    private void write(Path dir, String startedAt, List<Check> checks)
    {
        String takxVersion = null;
        try
        {
            takxVersion = programEnvironment.getPlatformVersionString();
        } catch (RuntimeException e)
        {
            log.warn("[takx-probe] no TAKX version", e);
        }
        final StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"plugin\": ").append(str(ID))
                .append(",\n  \"version\": ").append(str(VERSION))
                .append(",\n  \"takxVersion\": ").append(str(takxVersion))
                .append(",\n  \"startedAt\": ").append(str(startedAt))
                .append(",\n  \"finishedAt\": ").append(str(Instant.now().toString()))
                .append(",\n  \"checks\": [");
        for (int i = 0; i < checks.size(); i++)
        {
            final Check c = checks.get(i);
            sb.append(i == 0 ? "\n" : ",\n").append("    { \"id\": ").append(str(c.id()))
                    .append(", \"status\": ").append(str(c.status()))
                    .append(", \"detail\": ").append(str(c.detail()))
                    .append(", \"ms\": ").append(c.ms()).append(" }");
        }
        sb.append("\n  ]\n}\n");
        try
        {
            Files.createDirectories(dir);
            final Path tmp = Files.createTempFile(dir, "." + ID, ".tmp");
            Files.writeString(tmp, sb, StandardCharsets.UTF_8);
            Files.move(tmp, dir.resolve(ID + ".json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            log.info("[takx-probe] results written to {}", dir.resolve(ID + ".json"));
        } catch (IOException e)
        {
            log.error("[takx-probe] could not write results", e);
        }
    }

    private static String str(String s)
    {
        if (s == null) return "null";
        final StringBuilder b = new StringBuilder("\"");
        for (char ch : s.toCharArray())
        {
            switch (ch)
            {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
                }
            }
        }
        return b.append('"').toString();
    }
}
