package dev.atakreactive.takx.runtime;

import java.net.URI;
import java.util.Locale;
import java.util.function.UnaryOperator;

/**
 * Debug-only features, and what "release build" means (docs/decisions/7-release-build.md).
 * <p>
 * <b>Release build</b>: a runtime jar built without {@code -PtakxReactiveDevBuild=true}. {@code runtime/build.gradle}
 * stamps the mode into {@code RuntimeBuildInfo.RELEASE} (a compile-time constant) and into the jar manifest as
 * {@code TAKX-Reactive-Build: release|dev}. Release is the default, so a jar can only be a dev build on purpose.
 * <p>
 * The only debug feature is the <b>dev-server override</b> (the spike's {@code TAKX_SPIKE_URL}, for the CLI's
 * {@code dev} command in Phase 4): a plugin's panel loads a local dev server instead of its bundle. A dev build
 * reads it from the system property {@code takx.reactive.devUrl.<plugin id>} or the environment variable
 * {@code TAKX_REACTIVE_DEV_URL_<PLUGIN_ID>} (id upper-cased, other characters as {@code _}). A release build never
 * uses it: it logs that the override was ignored and serves the bundle.
 * <p>
 * <b>Dev server not answering</b> (#77, docs/decisions/77-dev-server-reconnect.md): in a dev build with a dev URL, a
 * failed page load shows {@link DevServerWait}'s waiting page, served by the plugin's asset server with its CSP,
 * which retries the dev URL (1 s, 2 s, 4 s, then every 5 s; not while the panel is paused, at once on resume) and
 * moves to it once it answers. The navigation lock allows exactly that move. Like the override, it exists only in dev
 * builds: a release jar doesn't contain the page's files, and nothing routes to it.
 */
final class DevMode
{
    static final String DEV_URL_PROPERTY_PREFIX = "takx.reactive.devUrl.";
    static final String DEV_URL_ENV_PREFIX = "TAKX_REACTIVE_DEV_URL_";

    private DevMode()
    {
    }

    /** True for a release build of the runtime (the default build). */
    static boolean releaseBuild()
    {
        return RuntimeBuildInfo.RELEASE;
    }

    static String envName(String owner)
    {
        return DEV_URL_ENV_PREFIX + owner.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
    }

    /**
     * The dev-server URL a plugin's panel should load instead of its bundle, or null to serve the bundle.
     *
     * @param release true in a release build: always null
     * @param props   system properties ({@code System::getProperty})
     * @param env     environment ({@code System::getenv})
     */
    static String devUrl(String owner, boolean release, UnaryOperator<String> props, UnaryOperator<String> env)
    {
        String url = props.apply(DEV_URL_PROPERTY_PREFIX + owner);
        String from = DEV_URL_PROPERTY_PREFIX + owner;
        if (url == null || url.isBlank())
        {
            url = env.apply(envName(owner));
            from = envName(owner);
        }
        if (url == null || url.isBlank()) return null;
        if (release)
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: {} is set but this runtime is a release build; ignoring it "
                    + "and serving the plugin's bundle", owner, from);
            return null;
        }
        if (!isLoopbackHttp(url))
        {
            ReactiveRuntime.log.warn("[takx-reactive] {}: ignoring {}={}: a dev server must be http on 127.0.0.1, "
                    + "localhost or [::1] with a port", owner, from, NavigationLock.forLog(url));
            return null;
        }
        ReactiveRuntime.log.warn("[takx-reactive] {}: DEV BUILD: loading the dev server {} ({}) instead of the bundle; "
                + "no session token", owner, url, from);
        return url;
    }

    static boolean isLoopbackHttp(String url)
    {
        try
        {
            final URI u = new URI(url);
            final String host = u.getHost();
            return "http".equalsIgnoreCase(u.getScheme()) && u.getRawUserInfo() == null && u.getPort() > 0
                    && host != null && (host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost")
                    || host.equals("[::1]"));
        } catch (Exception e)
        {
            return false;
        }
    }
}
