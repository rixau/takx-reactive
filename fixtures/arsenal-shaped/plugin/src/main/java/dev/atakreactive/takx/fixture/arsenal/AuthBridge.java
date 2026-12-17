package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * {@code window._authBridge}: the session. Signing in takes long (the store plugin waits for a browser redirect), so
 * {@link #signIn} returns at once and the result arrives as a {@code fixture-auth} event from a worker thread.
 *
 * <p>WORKAROUND(#151, removed by #187): every public method of this class is page API, so only the page's contract
 * ({@code web/src/bridge-contract.json}) is public; everything else is package-private, and
 * {@code BridgeContractTest} reflects over the public methods. Removed when bridges opt methods in.
 */
public final class AuthBridge
{
    private final ApiClient client;
    private final AuthState state;
    private final Executor workers;
    private volatile ReactivePanel panel;

    AuthBridge(ApiClient client, AuthState state, Executor workers)
    {
        this.client = client;
        this.state = state;
        this.workers = workers;
    }

    void attach(ReactivePanel panel)
    {
        this.panel = panel;
    }

    /** {@code {"signedIn","user","error"}}. JavaFX thread, no I/O. */
    public String getAuthState()
    {
        return state.json();
    }

    /**
     * Starts signing in; the fake API answers after {@code delayMs} (0 to 5000). Returns {@code {"pending":true}} at
     * once.
     * WORKAROUND(#147, removed by #189): long work never runs on the JavaFX thread that every panel shares; it runs on a worker and
     * answers through {@link ReactivePanel#emit}. Removed when the runtime gives bridges an async pattern.
     */
    public String signIn(String delayMs)
    {
        final int ms = FakeApi.delay("ms=" + delayMs);
        try
        {
            workers.execute(() -> {
                try
                {
                    final ApiClient.Response r = client.send("POST", "/login?ms=" + ms, ApiClient.READ_TIMEOUT_MS);
                    final String body = r.text();
                    if (r.status() == 200 && body.contains(FakeApi.TOKEN)) state.signedIn(FakeApi.TOKEN, FakeApi.USER);
                    else state.failed("sign-in answered " + r.status());
                } catch (Exception e)
                {
                    state.failed("sign-in failed: " + e);
                }
                emitState();
            });
        } catch (RejectedExecutionException e)
        {
            return Json.error("the plugin is stopping");
        }
        return "{\"pending\":true}";
    }

    /** Forgets the session. Returns the new state. */
    public String signOut()
    {
        state.signedOut();
        return state.json();
    }

    private void emitState()
    {
        final ReactivePanel p = panel;
        if (p != null && !p.isDestroyed()) p.emit(ArsenalShapedPlugin.AUTH_EVENT, state.json());
    }
}
