package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The spec's golden fixtures (spec/fixtures, spec/README.md "Golden fixtures") for JUnit, read with the bridge's own
 * codec. Phase 3 domain tests use it to run their method, event and type cases:
 * <pre>{@code
 * for (Map<String, Object> c : Fixtures.cases("methods/getSelfLocation.json")) { ... Fixtures.assertWire(c.get("returns"), actual); }
 * }</pre>
 * A domain's fixture JUnit lives in a class named {@code <Domain>FixturesTest} and runs cases through {@link #run},
 * which records each case that completed; a case that can't apply in a given build is recorded with
 * {@link #notApplicable}. ContractTest launches every {@code *FixturesTest} and fails unless every case of every
 * implemented method's fixture was recorded (review round 1 on PR #58: execution, not a filename match).
 */
final class Fixtures
{
    private Fixtures()
    {
    }

    /** One fixture case, run by a domain test. */
    @FunctionalInterface
    interface CaseRunner
    {
        void run(Map<String, Object> fixtureCase) throws Exception;
    }

    /** "fixture#case" for each case {@link #run} completed, in this JVM. */
    static final java.util.Set<String> RAN = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** "fixture#case" for each case declared not applicable, with why. */
    static final Map<String, String> NOT_APPLICABLE = new java.util.concurrent.ConcurrentHashMap<>();

    /** Runs {@code runner} on every case of {@code fixture} and records each that completes without throwing. */
    static void run(String fixture, CaseRunner runner) throws Exception
    {
        for (Map<String, Object> c : cases(fixture))
        {
            runner.run(c);
            RAN.add(fixture + "#" + c.get("name"));
        }
    }

    /** Runs one case of {@code fixture} and records it if it completes. */
    static void runCase(String fixture, Map<String, Object> fixtureCase, CaseRunner runner) throws Exception
    {
        runner.run(fixtureCase);
        RAN.add(fixture + "#" + fixtureCase.get("name"));
    }

    /** Records that case {@code name} of {@code fixture} can't apply here (say why), instead of running it. */
    static void notApplicable(String fixture, String name, String why)
    {
        NOT_APPLICABLE.put(fixture + "#" + name, why);
    }

    /** Whether the case ran or was declared not applicable. */
    static boolean accountedFor(String fixture, String name)
    {
        final String k = fixture + "#" + name;
        return RAN.contains(k) || NOT_APPLICABLE.containsKey(k);
    }

    /** The repository root (lib/build.gradle passes it; falls back to the parent of the working directory). */
    static Path repoRoot()
    {
        final String p = System.getProperty("takxReactive.repoRoot");
        return p != null ? Path.of(p) : Path.of("").toAbsolutePath().getParent();
    }

    static Path spec(String relative)
    {
        return repoRoot().resolve("spec").resolve(relative);
    }

    static String read(Path p)
    {
        try
        {
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e)
        {
            throw new UncheckedIOException(e);
        }
    }

    /** A fixture file ({@code methods/x.json}, {@code events/x.json}, {@code types/X.json}, {@code encoding.json}). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> load(String fixture)
    {
        return (Map<String, Object>) Json.parse(read(spec("fixtures/" + fixture)));
    }

    /** The fixture's cases. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> cases(String fixture)
    {
        return (List<Map<String, Object>>) load(fixture).get("cases");
    }

    /** Whether {@code wire} is a JSON-text wire value ({@code {"json": V, "schema": T}}). */
    static boolean isJsonWire(Object wire)
    {
        return wire instanceof Map<?, ?> m && m.containsKey("json") && m.containsKey("schema");
    }

    /**
     * The wire value as the bridge passes it: a string, number or boolean as is; a {@code {"json": V}} value as
     * canonical JSON text for V.
     */
    static Object wire(Object fixtureValue)
    {
        if (isJsonWire(fixtureValue)) return Json.encode(((Map<?, ?>) fixtureValue).get("json"));
        return fixtureValue;
    }

    /**
     * Asserts {@code actual} (what the bridge returned or emitted) matches the fixture's wire value: equal text for
     * plain strings; equal parsed JSON for {@code {"json": …}} values (key order and whitespace don't matter).
     */
    static void assertWire(Object expected, Object actual)
    {
        if (isJsonWire(expected))
        {
            assertEquals(((Map<?, ?>) expected).get("json"), Json.parse((String) actual), "JSON value of " + actual);
        } else
        {
            assertEquals(expected, actual);
        }
    }
}
