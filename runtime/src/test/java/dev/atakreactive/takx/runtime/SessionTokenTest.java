package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTokenTest
{
    @Test
    void randomAndUrlSafe()
    {
        final Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++)
        {
            final String t = SessionToken.random().value();
            assertTrue(t.matches("[A-Za-z0-9_-]{" + SessionToken.LENGTH + "}"), t);
            assertTrue(seen.add(t), "token repeated");
        }
    }

    @Test
    void stripRequiresTheExactTokenAsTheFirstSegment()
    {
        final SessionToken t = SessionToken.random();
        final String v = t.value();
        assertEquals("/", t.strip("/" + v + "/"));
        assertEquals("/assets/app.js", t.strip("/" + v + "/assets/app.js"));
        assertEquals("/" + v + "/x", t.strip("/" + v + "/" + v + "/x"));
        final String other = SessionToken.random().value();
        final String flipped = (v.charAt(0) == 'A' ? 'B' : 'A') + v.substring(1);
        for (String bad : new String[]{null, "", "/", "/index.html", "/assets/app.js", "/" + v, v + "/",
                "/" + other + "/", "/" + flipped + "/", "/" + v.substring(1) + "/", "/" + v + "x/",
                "/x" + v + "/", "//" + v + "/", "/" + v.toUpperCase() + "/"})
        {
            assertNull(t.strip(bad), String.valueOf(bad));
        }
    }

    @Test
    void redactShortensEveryIssuedToken()
    {
        final SessionToken a = SessionToken.random();
        final SessionToken b = SessionToken.random();
        final String line = "page http://127.0.0.1:1/" + a.value() + "/ and " + b.value() + " again " + a.value();
        final String r = SessionToken.redact(line);
        assertFalse(r.contains(a.value()), r);
        assertFalse(r.contains(b.value()), r);
        assertTrue(r.contains("/" + a.redacted() + "/"), r);
        assertEquals(a.value().substring(0, 4) + "…", a.redacted());
        assertEquals("no token here", SessionToken.redact("no token here"));
        assertNull(SessionToken.redact(null));
    }
}
