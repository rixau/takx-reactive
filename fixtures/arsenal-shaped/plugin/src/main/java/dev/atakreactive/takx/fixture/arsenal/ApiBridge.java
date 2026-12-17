package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.Base64;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * {@code window._apiBridge}: the registry, with the session attached. A short request runs synchronously; a long one,
 * and an image, run on a worker thread and answer as a {@code fixture-api} event.
 *
 * <p>The page can call only the {@code @BridgeMethod} methods, its contract ({@code web/src/bridge-contract.json}); see
 * {@code BridgeContractTest} (#187).
 */
public final class ApiBridge
{
    /** A synchronous request on the JavaFX thread is bounded by this (#147's workaround: short and bounded). */
    static final int SYNC_READ_TIMEOUT_MS = 2_000;

    private final ApiClient client;
    private final Executor workers;
    private volatile ReactivePanel panel;

    ApiBridge(ApiClient client, Executor workers)
    {
        this.client = client;
        this.workers = workers;
    }

    void attach(ReactivePanel panel)
    {
        this.panel = panel;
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

    /**
     * A long GET on a worker thread. Returns {@code {"accepted":id}} at once; the answer arrives as
     * {@code fixture-api} {@code {"id","kind":"response","status","body","thread"}}.
     * WORKAROUND(#147, removed by #189): worker thread plus {@link ReactivePanel#emit}, since a bridge call has no async form.
     */
    @BridgeMethod
    public String request(String id, String path)
    {
        return submit(id, () -> {
            final ApiClient.Response r = client.send("GET", path, ApiClient.READ_TIMEOUT_MS);
            return "\"kind\":\"response\",\"status\":" + r.status() + ",\"body\":" + Json.str(r.text());
        });
    }

    /**
     * An image the page can't load itself (it needs the session), fetched here and handed over as a {@code data:} URI
     * in {@code fixture-api} {@code {"id","kind":"image","status","dataUri"}}.
     * WORKAROUND(#149, Phase 3): base64 over the bridge, because a page can't load a sub-resource with the plugin's credential.
     * Removed when the runtime can serve such a request (Phase 3).
     */
    @BridgeMethod
    public String fetchImage(String id, String path)
    {
        return submit(id, () -> {
            final ApiClient.Response r = client.send("GET", path, ApiClient.READ_TIMEOUT_MS);
            final String type = r.type() == null ? "application/octet-stream" : r.type();
            final String uri = r.status() == 200 && type.startsWith("image/")
                    ? "data:" + type + ";base64," + Base64.getEncoder().encodeToString(r.body()) : null;
            return "\"kind\":\"image\",\"status\":" + r.status() + ",\"dataUri\":" + Json.str(uri);
        });
    }

    private interface Work
    {
        String run() throws Exception;
    }

    private String submit(String id, Work work)
    {
        final String idJson = Json.str(id == null ? "" : id);
        try
        {
            workers.execute(() -> {
                String fields;
                try
                {
                    fields = work.run();
                } catch (Exception e)
                {
                    fields = "\"kind\":\"error\",\"error\":" + Json.str(e.toString());
                }
                final ReactivePanel p = panel;
                if (p != null && !p.isDestroyed())
                    p.emit(ArsenalShapedPlugin.API_EVENT, "{\"id\":" + idJson + "," + fields + ",\"thread\":"
                            + Json.str(Thread.currentThread().getName()) + "}");
            });
        } catch (RejectedExecutionException e)
        {
            return Json.error("the plugin is stopping");
        }
        return "{\"accepted\":" + idJson + "}";
    }
}
