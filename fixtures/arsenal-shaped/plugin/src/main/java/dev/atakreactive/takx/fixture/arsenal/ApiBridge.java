package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * {@code window._apiBridge}: the registry, with the session attached. A short request runs synchronously; a long one is
 * an async method (#189): the page gets a {@code Promise}, and the request runs on the plugin's bridge
 * threads ({@code takx-reactive-arsenal-shaped-bridge-N}), never on the JavaFX thread every panel shares.
 *
 * <p>The page can call only the {@code @BridgeMethod} methods, its contract ({@code web/src/bridge-contract.json}); see
 * {@code BridgeContractTest} (#187).
 */
public final class ApiBridge
{
    /** A synchronous request on the JavaFX thread is bounded by this: short and bounded, or async. */
    static final int SYNC_READ_TIMEOUT_MS = 2_000;
    /** The async methods' timeout: above the client's own connect and read timeouts, so those answer first. */
    static final long ASYNC_TIMEOUT_MS = 15_000;

    private final ApiClient client;

    ApiBridge(ApiClient client)
    {
        this.client = client;
    }

    /**
     * A short GET, answered synchronously: {@code {"status","body"}} or {@code {"error"}}. Runs on the JavaFX thread,
     * so it is bounded by {@link ApiClient#CONNECT_TIMEOUT_MS} and {@link #SYNC_READ_TIMEOUT_MS}.
     */
    @BridgeMethod
    public String get(String path)
    {
        try
        {
            final ApiClient.Response r = client.send("GET", path, SYNC_READ_TIMEOUT_MS);
            return Json.response(r.status(), r.text());
        } catch (Exception e)
        {
            return Json.error(e.toString());
        }
    }

    /** How long {@link #slowSync} holds the JavaFX thread: past the runtime's 250 ms slow-call warning (#190). */
    static final int SLOW_SYNC_MS = 400;

    /**
     * Deliberately slow and synchronous (#190): holds the JavaFX thread {@link #SLOW_SYNC_MS} ms, so the e2e can check
     * that the runtime's slow-call watchdog logs a warning naming this plugin, bridge and method, and never
     * {@code note}. Never do this in a real plugin: make such a method async.
     */
    @BridgeMethod
    public String slowSync(String note) throws InterruptedException
    {
        Thread.sleep(SLOW_SYNC_MS);
        return "{\"slept\":" + SLOW_SYNC_MS + "}";
    }

    /**
     * A long GET, async (#189): resolves {@code {"status","body","thread"}}; a failed request rejects the promise with
     * the exception's text. 0.1 needed a worker thread and an event for this (#147).
     */
    @BridgeMethod(async = true, timeoutMillis = ASYNC_TIMEOUT_MS)
    public String request(String path) throws Exception
    {
        final ApiClient.Response r = client.send("GET", path, ApiClient.READ_TIMEOUT_MS);
        return "{\"status\":" + r.status() + ",\"body\":" + Json.str(r.text()) + ",\"thread\":"
                + Json.str(Thread.currentThread().getName()) + "}";
    }
}
