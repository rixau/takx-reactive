package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The dev-server override exists in dev builds only (docs/decisions/7-release-build.md). */
class DevModeTest
{
    private static final UnaryOperator<String> NONE = k -> null;

    private static UnaryOperator<String> of(String key, String value)
    {
        return Map.of(key, value)::get;
    }

    @Test
    void releaseBuildIgnoresTheOverrideFromEverySource()
    {
        final UnaryOperator<String> prop = of("takx.reactive.devUrl.my-plugin", "http://127.0.0.1:5173/");
        final UnaryOperator<String> env = of("TAKX_REACTIVE_DEV_URL_MY_PLUGIN", "http://127.0.0.1:5173/");
        assertNull(DevMode.devUrl("my-plugin", true, prop, NONE));
        assertNull(DevMode.devUrl("my-plugin", true, NONE, env));
        assertNull(DevMode.devUrl("my-plugin", true, prop, env));
    }

    @Test
    void devBuildUsesTheOverridePropertyFirst()
    {
        assertEquals("http://127.0.0.1:5173/", DevMode.devUrl("my-plugin", false,
                of("takx.reactive.devUrl.my-plugin", "http://127.0.0.1:5173/"), NONE));
        assertEquals("http://localhost:5174/", DevMode.devUrl("my.plugin", false, NONE,
                of("TAKX_REACTIVE_DEV_URL_MY_PLUGIN", "http://localhost:5174/")));
        assertEquals("http://127.0.0.1:1/", DevMode.devUrl("p", false, of("takx.reactive.devUrl.p", "http://127.0.0.1:1/"),
                of("TAKX_REACTIVE_DEV_URL_P", "http://127.0.0.1:2/")));
        assertNull(DevMode.devUrl("other-plugin", false, of("takx.reactive.devUrl.my-plugin", "http://127.0.0.1:5173/"),
                NONE), "only the plugin's own override");
        assertNull(DevMode.devUrl("p", false, NONE, NONE));
    }

    @Test
    void evenADevBuildOnlyLoadsALoopbackHttpDevServer()
    {
        for (String bad : new String[]{"https://evil.example/", "http://evil.example:5173/", "http://192.168.1.2:5173/",
                "file:///tmp/index.html", "http://127.0.0.1/", "http://u@127.0.0.1:5173/", "nonsense"})
        {
            assertNull(DevMode.devUrl("p", false, of("takx.reactive.devUrl.p", bad), NONE), bad);
        }
    }

    @Test
    void envNames()
    {
        assertEquals("TAKX_REACTIVE_DEV_URL_TAKX_REACTIVE_EXAMPLE", DevMode.envName("takx-reactive-example"));
        assertEquals("TAKX_REACTIVE_DEV_URL_A_B_C", DevMode.envName("a.b_c"));
    }
}
