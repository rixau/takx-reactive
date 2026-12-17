package dev.atakreactive.takx.fixture.arsenal;

import dev.atakreactive.takx.runtime.RouteResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The icon route (#230): an allowlisted id, fetched with the session; the page's path never reaches a URL. */
class IconRouteTest
{
    private FakeApi api;
    private AuthState auth;
    private final List<String> fetched = new ArrayList<>();

    @BeforeEach
    void start() throws IOException
    {
        api = FakeApi.start();
        auth = new AuthState();
    }

    @AfterEach
    void stop()
    {
        api.close();
    }

    private IconRoute route()
    {
        return new IconRoute(new ApiClient(api.baseUrl(), auth)
        {
            @Override
            Response send(String method, String path, int readTimeoutMs) throws IOException
            {
                fetched.add(method + " " + path);
                return super.send(method, path, readTimeoutMs);
            }
        });
    }

    @Test
    void signedInTheIconComesWithTheSession() throws Exception
    {
        auth.signedIn(FakeApi.TOKEN, FakeApi.USER);
        final RouteResponse r = route().icon("fixture");
        assertEquals(200, r.status());
        assertEquals("image/png", r.contentType());
        assertEquals(FakeApi.ICON.length, r.length());
        assertEquals(List.of("GET /icon.png"), fetched);
    }

    @Test
    void signedOutIs401AndNotTheImage() throws Exception
    {
        final RouteResponse r = route().icon("fixture");
        assertEquals(401, r.status());
        assertTrue(r.contentType().startsWith("text/plain"), r.contentType());
        assertEquals(List.of("GET /icon.png"), fetched);
    }

    @Test
    void onlyAllowlistedIdsAreFetched() throws Exception
    {
        auth.signedIn(FakeApi.TOKEN, FakeApi.USER);
        final IconRoute route = route();
        for (String bad : new String[]{null, "", "icon.png", "/icon.png", "fixture/", "fixture.png", "../icon.png",
                "..%2Ficon.png", "FIXTURE", "fixture?x=1", "me", "/me", "//evil.example/icon.png", "http://evil/x"})
        {
            assertEquals(404, route.icon(bad).status(), String.valueOf(bad));
        }
        assertEquals(List.of(), fetched, "nothing the page sends becomes a request");
    }
}
