package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.ReactivePanel;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * {@code window._authBridge}: the session. Signing in takes long (the store plugin waits for a browser redirect), so
 * {@link #signIn} returns at once and the result arrives as a {@code fixture-auth} event from a worker thread.
 *
 * <p>The page can call only the {@code @BridgeMethod} methods, the page's contract ({@code web/src/bridge-contract.json},
 * checked by {@code BridgeContractTest}); {@link #sessionToken} is public for the plugin's Java and the e2e check
 * {@code unmarked-method-unreachable} shows the page can't reach it (#187, which replaced 0.1's package-private
 * discipline, #151).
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
    @BridgeMethod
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
    @BridgeMethod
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

    /**
     * Java-facing: the session's credential, for the plugin's other classes. Public but not {@code @BridgeMethod}, so
     * never page API (#187); in 0.1 any public method was, and this would have handed the page the token.
     */
    public String sessionToken()
    {
        return state.token();
    }

    /** Forgets the session. Returns the new state. */
    @BridgeMethod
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
