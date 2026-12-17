package dev.atakreactive.takx.runtime;

/**
 * Answers requests for a path prefix on a panel's asset server (#227): the plugin's own sub-resources, such as an
 * image it fetches with its credential, loaded by the page with a plain same-origin URL
 * ({@code <img src="x/icon/42">}). The credential stays in Java: the page only ever sees the bytes.
 * Registered with {@link ReactivePanel.Builder#addRoute(String, RouteHandler)}, which lists the rules.
 * <p>
 * <b>Threads.</b> {@link #handle} runs on the asset server's route threads ({@code takx-reactive-<plugin id>-route-N},
 * at most {@link ReactivePanel#ROUTE_THREADS} per asset server), never on the JavaFX thread, the EDT or the threads
 * that serve the bundle, so it may block: network I/O belongs here. It must answer within the route's timeout
 * (default {@link ReactivePanel#DEFAULT_ROUTE_TIMEOUT_MILLIS} ms), or the page gets {@code 504} and the thread is
 * interrupted. Several requests can run at once: the handler must be thread-safe.
 */
@FunctionalInterface
public interface RouteHandler
{
    /**
     * Answers one request.
     *
     * @return the response; null is a {@code 404}
     * @throws Exception anything: the page gets {@code 500} and the exception is logged (with the request path's
     *                   session token redacted; never the query)
     */
    RouteResponse handle(RouteRequest request) throws Exception;
}
