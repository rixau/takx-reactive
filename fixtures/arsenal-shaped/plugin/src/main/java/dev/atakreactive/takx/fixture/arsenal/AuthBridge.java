package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.BridgeMethod;
import dev.atakreactive.takx.runtime.ReactivePanel;


/**
 * {@code window._authBridge}: the session. Signing in takes long (the store plugin waits for a browser redirect), so
 * {@link #signIn} is async (#189): it runs on the plugin's bridge threads and its promise resolves with the new state.
 * The state is also pushed as a {@code fixture-auth} event, which every view of the session listens to (and which a
 * hidden panel gets on show, #186).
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
    private volatile ReactivePanel panel;

    AuthBridge(ApiClient client, AuthState state)
    {
        this.client = client;
        this.state = state;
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
     * Signs in; the fake API answers after {@code delayMs} (0 to 5000). Async (#189): resolves with the new state
     * {@code {"signedIn","user","error"}}, and emits it as {@code fixture-auth}. 0.1 ran this on a worker thread and
     * answered only through the event (#147).
     */
    @BridgeMethod(async = true, timeoutMillis = ApiBridge.ASYNC_TIMEOUT_MS)
    public String signIn(String delayMs)
    {
        final int ms = FakeApi.delay("ms=" + delayMs);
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
        return state.json();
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
