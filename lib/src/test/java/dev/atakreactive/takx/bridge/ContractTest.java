package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java side of the three-way contract check (rixau/atak-reactive#12, spec/README.md "Coverage check"; the SDK
 * side is sdk/src/__tests__/spec.test.ts): {@link TakxBridge} against {@code sdk/src/types/bridge.ts},
 * {@code types/events.ts} and {@code spec/}.
 * <ul>
 * <li>Every {@code NativeBridge} method is either implemented on its domain's Java interface, with the same arity
 * and wire types, or listed in that domain's {@code PENDING} (in the domain's own file); not both, not neither.</li>
 * <li>Every event (each {@code AtakEventMap} key and {@code __takxHostEvent}) is in exactly one of its domain's
 * {@code EVENTS} or {@code PENDING} events; every stream the bridge creates is for a declared event.</li>
 * <li>{@link TakxBridge} has no public method the SDK doesn't know, apart from its documented Java-facing ones.</li>
 * <li>Every fixture loads with the bridge's codec and its JSON values round-trip through it; {@code encoding.json}
 * is matched exactly; every implemented method's fixture is exercised by some lib test.</li>
 * </ul>
 * Each Phase 3 ticket empties its domain's lists; the phase verifier checks {@link #pendingSummary} is empty.
 */
class ContractTest
{
    /** Public methods of TakxBridge that are for Java, not the page (TakxBridge's class comment). */
    private static final Set<String> JAVA_FACING = Set.of("emit", "isSubscribed", "subscriptions", "panelAttached",
            "pageLoading");

    record TsMethod(String name, List<String> paramTypes, String returnType)
    {
    }

    // --- bridge.ts / events.ts / spec parsing

    static String repoFile(String relative)
    {
        return Fixtures.read(Fixtures.repoRoot().resolve(relative));
    }

    /** bridge.ts interfaces and their methods, in order. */
    static Map<String, List<TsMethod>> tsInterfaces()
    {
        final String src = repoFile("sdk/src/types/bridge.ts");
        final Map<String, List<TsMethod>> out = new LinkedHashMap<>();
        final Matcher iface = Pattern.compile("export interface (\\w+) \\{(.*?)\\n}", Pattern.DOTALL).matcher(src);
        final Pattern method = Pattern.compile("^\\s+(\\w+)\\(([^)]*)\\):\\s*(\\w+);", Pattern.MULTILINE);
        while (iface.find())
        {
            final List<TsMethod> ms = new ArrayList<>();
            final Matcher m = method.matcher(iface.group(2));
            while (m.find())
            {
                final List<String> types = new ArrayList<>();
                for (String p : m.group(2).split(","))
                {
                    if (p.isBlank()) continue;
                    types.add(p.substring(p.indexOf(':') + 1).trim());
                }
                ms.add(new TsMethod(m.group(1), types, m.group(3)));
            }
            out.put(iface.group(1), ms);
        }
        return out;
    }

    /** The interfaces NativeBridge extends. */
    static List<String> nativeBridgeDomains()
    {
        final Matcher m = Pattern.compile("export interface NativeBridge\\s+extends([^{]+)\\{").matcher(repoFile("sdk/src/types/bridge.ts"));
        assertTrue(m.find(), "NativeBridge not found in bridge.ts");
        final List<String> out = new ArrayList<>();
        for (String s : m.group(1).split(",")) out.add(s.trim());
        return out;
    }

    /** AtakEventMap's keys. */
    static Set<String> atakEvents()
    {
        final Matcher m = Pattern.compile("export type AtakEventMap = \\{(.*?)\\n};", Pattern.DOTALL).matcher(repoFile("sdk/src/types/events.ts"));
        assertTrue(m.find(), "AtakEventMap not found in events.ts");
        final Set<String> out = new LinkedHashSet<>();
        final Matcher k = Pattern.compile("^  (\\w+):", Pattern.MULTILINE).matcher(m.group(1));
        while (k.find()) out.add(k.group(1));
        return out;
    }

    record Contract(String file, String tsInterface, List<String> methods, List<String> events, Map<String, String> fixtures)
    {
    }

    /** spec/contract/*.yaml, read by its fixed line layout (spec/README.md), by interface. */
    static Map<String, Contract> contracts() throws IOException
    {
        final Map<String, Contract> out = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(Fixtures.spec("contract")))
        {
            for (Path f : files.sorted().toList())
            {
                String iface = null;
                String current = null;
                final List<String> methods = new ArrayList<>();
                final List<String> events = new ArrayList<>();
                final Map<String, String> fixtures = new LinkedHashMap<>();
                for (String line : Files.readAllLines(f))
                {
                    if (line.startsWith("interface: ")) iface = line.substring("interface: ".length()).trim();
                    final Matcher id = Pattern.compile("^  - id: (JM|EV|TY)-(\\w+)").matcher(line);
                    if (id.find())
                    {
                        current = id.group(1).equals("TY") ? null : id.group(2);
                        if (id.group(1).equals("JM")) methods.add(id.group(2));
                        if (id.group(1).equals("EV")) events.add(id.group(2));
                    }
                    if (current != null && line.startsWith("    fixture: ")) fixtures.put(current, line.substring("    fixture: ".length()).trim());
                }
                out.put(iface, new Contract(f.getFileName().toString(), iface, methods, events, fixtures));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<String> list(Class<?> domainClass, String field, boolean pendingEvents)
    {
        try
        {
            final var f = domainClass.getDeclaredField(field);
            f.setAccessible(true);
            final Object v = f.get(null);
            if (v instanceof Pending p) return pendingEvents ? p.events() : p.methods();
            return (List<String>) v;
        } catch (ReflectiveOperationException e)
        {
            throw new AssertionError(domainClass.getSimpleName() + " has no static " + field, e);
        }
    }

    static List<String> pendingMethods(Domains.Entry e)
    {
        return list(e.domainClass(), "PENDING", false);
    }

    static List<String> pendingEvents(Domains.Entry e)
    {
        return list(e.domainClass(), "PENDING", true);
    }

    static List<String> events(Domains.Entry e)
    {
        return list(e.domainClass(), "EVENTS", false);
    }

    /** The JS methods a domain's Java interface declares (public, not static). */
    static List<Method> declared(Class<?> javaInterface)
    {
        final List<Method> out = new ArrayList<>();
        for (Method m : javaInterface.getDeclaredMethods())
        {
            if (Modifier.isPublic(m.getModifiers()) && !Modifier.isStatic(m.getModifiers()) && !m.isSynthetic()) out.add(m);
        }
        return out;
    }

    static String javaType(String ts)
    {
        return switch (ts)
        {
            case "string" -> "java.lang.String";
            case "number" -> "double";
            case "boolean" -> "boolean";
            case "void" -> "void";
            default -> throw new AssertionError("bridge.ts uses a wire type the bridge can't take: " + ts);
        };
    }

    // --- the checks

    @Test
    void everyNativeBridgeDomainHasAJavaInterfaceAndADomainClass() throws IOException
    {
        final List<String> ts = nativeBridgeDomains();
        final List<String> java = Domains.ALL.stream().map(Domains.Entry::tsInterface).toList();
        assertEquals(new TreeSet<>(ts), new TreeSet<>(java), "Domains.ALL vs NativeBridge's interfaces");
        final Map<String, Contract> contracts = contracts();
        for (Domains.Entry e : Domains.ALL)
        {
            assertEquals(e.tsInterface(), e.javaInterface().getSimpleName(), "Java interface name");
            assertTrue(e.javaInterface().isInterface() && Modifier.isPublic(e.javaInterface().getModifiers()),
                    e.javaInterface() + " must be a public interface (WebKit calls methods of public types only)");
            assertTrue(e.javaInterface().isAssignableFrom(TakxBridge.class), "TakxBridge implements " + e.tsInterface());
            final Contract c = contracts.get(e.tsInterface());
            assertTrue(c != null && c.file().equals(e.contract()), e.tsInterface() + " is in spec/contract/" + e.contract());
        }
    }

    @Test
    void everyMethodIsImplementedOrPendingInItsDomain()
    {
        final Map<String, List<TsMethod>> ts = tsInterfaces();
        final List<String> problems = new ArrayList<>();
        for (Domains.Entry e : Domains.ALL)
        {
            final Map<String, TsMethod> expected = new LinkedHashMap<>();
            for (TsMethod m : ts.get(e.tsInterface())) expected.put(m.name(), m);
            final List<String> pending = pendingMethods(e);
            final Set<String> implemented = new LinkedHashSet<>();
            for (Method m : declared(e.javaInterface()))
            {
                final TsMethod t = expected.get(m.getName());
                if (t == null)
                {
                    problems.add(e.javaInterface().getSimpleName() + "." + m.getName() + " is not a " + e.tsInterface()
                            + " method in bridge.ts");
                    continue;
                }
                implemented.add(m.getName());
                final List<String> want = t.paramTypes().stream().map(ContractTest::javaType).toList();
                final List<String> got = Stream.of(m.getParameterTypes()).map(Class::getName).toList();
                if (!want.equals(got) || !javaType(t.returnType()).equals(m.getReturnType().getName()))
                {
                    problems.add(m.getName() + " is " + m.getReturnType().getName() + " " + got + ", bridge.ts says "
                            + t.returnType() + " " + t.paramTypes());
                }
                if (e.javaInterface() != CoreBridge.class && !m.isDefault())
                {
                    problems.add(m.getName() + " must be a default method delegating to " + e.domainClass().getSimpleName());
                }
            }
            for (String name : expected.keySet())
            {
                final boolean impl = implemented.contains(name);
                final boolean listed = pending.contains(name);
                if (!impl && !listed) problems.add(e.tsInterface() + "." + name + " is neither implemented nor in "
                        + e.domainClass().getSimpleName() + ".PENDING");
                if (impl && listed) problems.add(e.tsInterface() + "." + name + " is implemented but still in "
                        + e.domainClass().getSimpleName() + ".PENDING (stale)");
            }
            for (String p : pending)
            {
                if (!expected.containsKey(p)) problems.add(e.domainClass().getSimpleName() + ".PENDING lists " + p
                        + ", which isn't a " + e.tsInterface() + " method");
            }
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void takxBridgeHasNoPublicMethodTheSdkDoesNotKnow()
    {
        final Map<String, Integer> arity = new LinkedHashMap<>();
        tsInterfaces().forEach((iface, ms) -> {
            if (nativeBridgeDomains().contains(iface)) ms.forEach(m -> arity.put(m.name(), m.paramTypes().size()));
        });
        final List<String> problems = new ArrayList<>();
        for (Method m : TakxBridge.class.getMethods())
        {
            if (m.getDeclaringClass() == Object.class || Modifier.isStatic(m.getModifiers())) continue;
            if (JAVA_FACING.contains(m.getName())) continue;
            final Integer n = arity.get(m.getName());
            if (n == null) problems.add("TakxBridge." + m.getName() + " is public but not a NativeBridge method");
            else if (n != m.getParameterCount()) problems.add("TakxBridge." + m.getName() + " takes " + m.getParameterCount()
                    + " arguments, bridge.ts " + n);
        }
        assertEquals(List.of(), problems);
    }

    /**
     * #187: the page sees exactly the contract. Every {@code JM-} method of {@code spec/contract/*.yaml} that isn't
     * pending is a {@code @BridgeMethod} of {@link TakxBridge}, and every {@code @BridgeMethod} is such a method.
     */
    @Test
    void theCoreBridgeMarksExactlyItsContract() throws IOException
    {
        final Set<String> pending = new TreeSet<>();
        for (Domains.Entry e : Domains.ALL) pending.addAll(pendingMethods(e));
        final Set<String> contract = new TreeSet<>();
        for (Contract c : contracts().values()) contract.addAll(c.methods());
        contract.removeAll(pending);
        final Set<String> marked = new TreeSet<>(dev.atakreactive.takx.runtime.BridgeMethods.exposedBy(TakxBridge.class));
        final List<String> problems = new ArrayList<>();
        for (String m : contract) if (!marked.contains(m)) problems.add(m + " is in spec/contract but not @BridgeMethod");
        for (String m : marked) if (!contract.contains(m)) problems.add(m + " is @BridgeMethod but not in spec/contract");
        assertEquals(List.of(), problems);
        for (String javaFacing : JAVA_FACING) assertTrue(!marked.contains(javaFacing), javaFacing + " is page API");
    }

    @Test
    void everyEventIsEmittedOrPendingInItsDomain() throws IOException
    {
        final Map<String, Contract> contracts = contracts();
        final Set<String> specEvents = new TreeSet<>();
        contracts.values().forEach(c -> specEvents.addAll(c.events()));
        final Set<String> sdkEvents = new TreeSet<>(atakEvents());
        sdkEvents.add("__takxHostEvent");
        assertEquals(sdkEvents, specEvents, "events.ts (plus __takxHostEvent) vs the spec's EV- entries");

        final List<String> problems = new ArrayList<>();
        final Set<String> declared = new LinkedHashSet<>();
        for (Domains.Entry e : Domains.ALL)
        {
            final List<String> mine = contracts.get(e.tsInterface()).events();
            final List<String> emitted = events(e);
            final List<String> pending = pendingEvents(e);
            declared.addAll(emitted);
            for (String ev : mine)
            {
                if (emitted.contains(ev) == pending.contains(ev))
                {
                    problems.add(ev + " must be in exactly one of " + e.domainClass().getSimpleName() + ".EVENTS and its PENDING");
                }
            }
            for (String ev : emitted) if (!mine.contains(ev)) problems.add(e.domainClass().getSimpleName() + ".EVENTS has " + ev
                    + ", not a " + e.tsInterface() + " event in the spec");
            for (String ev : pending) if (!mine.contains(ev)) problems.add(e.domainClass().getSimpleName() + ".PENDING has " + ev
                    + ", not a " + e.tsInterface() + " event in the spec");
        }
        // A stream can only exist for an event its domain declares it emits.
        final TakxBridge bridge = new TakxBridge(() -> "5.8.0");
        for (EventStream<?> s : bridge.ctx.streams())
        {
            if (!declared.contains(s.event())) problems.add("a stream emits " + s.event() + ", which no domain lists in EVENTS");
        }
        assertEquals(List.of(), problems);
    }

    @Test
    void everyFixtureLoadsAndRoundTripsThroughTheCodec() throws IOException
    {
        final List<String> problems = new ArrayList<>();
        final Map<String, Contract> contracts = contracts();
        for (Contract c : contracts.values())
        {
            for (String m : c.methods())
            {
                final String f = c.fixtures().get(m);
                if (!("methods/" + m + ".json").equals(f)) problems.add("JM-" + m + " fixture is " + f);
                else if (!m.equals(Fixtures.load(f).get("method"))) problems.add(f + " is not for " + m);
            }
            for (String ev : c.events())
            {
                final String f = c.fixtures().get(ev);
                if (!("events/" + ev + ".json").equals(f)) problems.add("EV-" + ev + " fixture is " + f);
            }
        }
        int values = 0;
        try (Stream<Path> all = Files.walk(Fixtures.spec("fixtures")))
        {
            for (Path p : all.filter(p -> p.toString().endsWith(".json")).sorted().toList())
            {
                final String rel = Fixtures.spec("fixtures").relativize(p).toString().replace('\\', '/');
                final Object doc = Fixtures.load(rel);
                // The whole file, and every JSON value in it, survives encode -> parse unchanged.
                assertEquals(doc, Json.parse(Json.encode(doc)), rel);
                values += roundTripWireValues(doc, rel, problems);
            }
        }
        assertTrue(values > 100, "only " + values + " wire JSON values found");
        assertEquals(List.of(), problems);
    }

    /** Checks every {"json": V} wire value (and each event payload / type value) round-trips as JSON text. */
    private static int roundTripWireValues(Object node, String where, List<String> problems)
    {
        int n = 0;
        if (node instanceof Map<?, ?> m)
        {
            if (Fixtures.isJsonWire(m)) n += check(m.get("json"), where, problems);
            for (String k : List.of("payload", "value")) if (m.containsKey(k)) n += check(m.get(k), where, problems);
            for (Object v : m.values()) n += roundTripWireValues(v, where, problems);
        } else if (node instanceof List<?> l)
        {
            for (Object v : l) n += roundTripWireValues(v, where, problems);
        }
        return n;
    }

    private static int check(Object value, String where, List<String> problems)
    {
        final String text = Json.encode(value);
        if (!java.util.Objects.equals(value, Json.parse(text))) problems.add(where + ": " + text + " doesn't read back");
        if (text.contains(" ") || text.contains(" ") || text.contains("<") || text.contains(">"))
        {
            problems.add(where + ": " + text + " isn't script-safe");
        }
        return 1;
    }

    @Test
    void theEncoderMatchesEncodingJsonExactly()
    {
        // spec BHV-TX-03, and the defect #44 fixes (BHV-HI-14): U+2028/U+2029 escaped in every payload.
        final List<Map<String, Object>> cases = Fixtures.cases("encoding.json");
        assertTrue(cases.size() >= 8);
        for (Map<String, Object> c : cases)
        {
            final String value = (String) c.get("value");
            assertEquals(c.get("json"), Json.encode(value), (String) c.get("name"));
            assertEquals(value, Json.parse((String) c.get("json")), (String) c.get("name"));
            assertEquals(c.get("json"), Json.canonical((String) c.get("json")), "canonical is idempotent");
        }
    }

    /**
     * Every case of every implemented method's fixture is run (or declared not applicable) by a
     * {@code *FixturesTest}: launched here, and checked against what {@link Fixtures#run} recorded as completed.
     */
    @Test
    void everyImplementedMethodsFixtureCasesRun() throws IOException
    {
        final org.junit.platform.launcher.listeners.SummaryGeneratingListener summary =
                new org.junit.platform.launcher.listeners.SummaryGeneratingListener();
        final org.junit.platform.launcher.LauncherDiscoveryRequest request =
                org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder.request()
                        .selectors(org.junit.platform.engine.discovery.DiscoverySelectors.selectPackage(getClass().getPackageName()))
                        .filters(org.junit.platform.engine.discovery.ClassNameFilter.includeClassNamePatterns(".*FixturesTest"))
                        .build();
        org.junit.platform.launcher.core.LauncherFactory.create().execute(request, summary);
        final var s = summary.getSummary();
        assertTrue(s.getTestsSucceededCount() > 0, "no *FixturesTest ran");
        assertEquals(0, s.getTotalFailureCount(), () -> s.getFailures().stream()
                .map(f -> f.getTestIdentifier().getDisplayName() + ": " + f.getException()).toList().toString());

        final List<String> problems = new ArrayList<>();
        for (Domains.Entry e : Domains.ALL)
        {
            for (Method m : declared(e.javaInterface()))
            {
                final String f = "methods/" + m.getName() + ".json";
                for (Map<String, Object> c : Fixtures.cases(f))
                {
                    if (!Fixtures.accountedFor(f, (String) c.get("name")))
                    {
                        problems.add(m.getName() + " is implemented but no *FixturesTest ran " + f + " case \"" + c.get("name") + "\"");
                    }
                }
            }
        }
        assertEquals(List.of(), problems);
    }

    /** What is still pending, per domain: the phase verifier requires this to be empty at the end of Phase 3. */
    static Map<String, List<String>> pendingSummary()
    {
        final Map<String, List<String>> out = new LinkedHashMap<>();
        for (Domains.Entry e : Domains.ALL)
        {
            final List<String> all = new ArrayList<>(pendingMethods(e));
            pendingEvents(e).forEach(ev -> all.add("event " + ev));
            if (!all.isEmpty()) out.put(e.domainClass().getSimpleName(), all);
        }
        return out;
    }

    /** Prints what is pending (the test log is where the phase verifier reads it). */
    @Test
    void pendingListsAreReported()
    {
        final Map<String, List<String>> p = pendingSummary();
        System.out.println("[contract] pending per domain: " + (p.isEmpty() ? "none" : p));
    }
}
