package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.NAVIGATE;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.NEW_WINDOW;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.REDIRECT;
import static dev.atakreactive.takx.runtime.NavigationPolicy.Action.SUBMIT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The navigation lock's decision function (rixau/atak-reactive#94). */
class NavigationPolicyTest
{
    private final NavigationPolicy policy = new NavigationPolicy("http://127.0.0.1:41234/tok/");

    @Test
    void originIsSchemeHostPort()
    {
        assertEquals("http://127.0.0.1:41234", policy.origin());
        assertEquals("http://localhost:80", NavigationPolicy.originOf("http://LOCALHOST/x"));
        assertEquals("http://[::1]:5173", NavigationPolicy.originOf("http://[::1]:5173/"));
        assertThrows(IllegalArgumentException.class, () -> new NavigationPolicy("about:blank"));
    }

    @Test
    void sameOriginIsAllowedForEveryFrameAction()
    {
        for (NavigationPolicy.Action a : new NavigationPolicy.Action[]{NAVIGATE, REDIRECT, SUBMIT})
        {
            for (String url : new String[]{"http://127.0.0.1:41234/tok/", "http://127.0.0.1:41234/tok/a/b.html?x=1#y",
                    "HTTP://127.0.0.1:41234/other", "http://127.0.0.1:41234/"})
            {
                assertTrue(policy.allows(a, url), a + " " + url);
            }
        }
    }

    @Test
    void everythingElseIsBlocked()
    {
        for (NavigationPolicy.Action a : NavigationPolicy.Action.values())
        {
            for (String url : new String[]{
                    "https://example.com/", "http://example.com:41234/",
                    "http://127.0.0.1:41235/tok/",           // another port: another plugin's origin
                    "http://127.0.0.1/tok/",                 // default port
                    "https://127.0.0.1:41234/tok/",          // another scheme
                    "http://localhost:41234/tok/",           // same machine, another host name
                    "http://127.0.0.2:41234/", "http://[::1]:41234/",
                    "http://127.0.0.1:41234@evil.example/",  // user info: the host is evil.example
                    "http://evil.example#@127.0.0.1:41234/",
                    "data:text/html,<script>1</script>", "javascript:alert(1)", "file:///etc/passwd",
                    "jar:file:/x.jar!/web/index.html", "blob:http://127.0.0.1:41234/uuid", "about:config",
                    "not a url", "", null})
            {
                assertFalse(policy.allows(a, url), a + " " + url);
            }
        }
    }

    @Test
    void emptyFramesAreAllowedButNoNewWindowEver()
    {
        assertTrue(policy.allows(NAVIGATE, "about:blank"));
        assertTrue(policy.allows(NAVIGATE, "about:blank#x"));
        assertTrue(policy.allows(NAVIGATE, "about:srcdoc"));
        assertFalse(policy.allows(NAVIGATE, "about:blankx"));
        assertFalse(policy.allows(NEW_WINDOW, "http://127.0.0.1:41234/tok/"), "same-origin popups are blocked too");
        assertFalse(policy.allows(NEW_WINDOW, "about:blank"));
    }
}
