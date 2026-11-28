package dev.atakreactive.takx.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The secret path prefix an asset server requires on every request: {@code http://127.0.0.1:<port>/<token>/...}.
 * Random for each server start, so for each TAKX run (docs/decisions/7-session-token-and-port.md). Without it
 * the server answers 403, so other local processes and pages in a browser can't read a plugin's bundle even though
 * its port is saved and predictable.
 * <p>
 * The token must never reach a log in full. Every token handed out is remembered here, and {@link #redact} replaces
 * it with its first four characters in any text the runtime logs (page locations, console sources, request paths).
 */
final class SessionToken
{
    /** 32 random bytes, base64url without padding: 43 characters of {@code [A-Za-z0-9_-]}. */
    static final int LENGTH = 43;
    private static final int SHOWN = 4;
    private static final SecureRandom random = new SecureRandom();
    private static final Set<String> issued = ConcurrentHashMap.newKeySet();

    private final String value;
    private final byte[] bytes;

    private SessionToken(String value)
    {
        this.value = value;
        this.bytes = value.getBytes(StandardCharsets.US_ASCII);
        issued.add(value);
    }

    /** A new random token. */
    static SessionToken random()
    {
        final byte[] b = new byte[32];
        random.nextBytes(b);
        return new SessionToken(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
    }

    /** The token itself. Never log it; log {@link #redacted()}. */
    String value()
    {
        return value;
    }

    /** {@code /<token>/}: the path every served URL starts with. */
    String pathPrefix()
    {
        return "/" + value + "/";
    }

    /** The first characters and an ellipsis, for logs. */
    String redacted()
    {
        return value.substring(0, SHOWN) + "…";
    }

    /**
     * Checks a request path and removes the token from it.
     *
     * @param path the decoded request path
     * @return the rest of the path, starting with {@code /}, or null if the path doesn't start with
     * {@code /<token>/} (compared in constant time)
     */
    String strip(String path)
    {
        if (path == null || path.length() < LENGTH + 2 || path.charAt(0) != '/' || path.charAt(LENGTH + 1) != '/')
        {
            return null;
        }
        final byte[] given = path.substring(1, LENGTH + 1).getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(given, bytes) ? path.substring(LENGTH + 1) : null;
    }

    /** {@code text} with every token this runtime has issued shortened to its first four characters. */
    static String redact(String text)
    {
        if (text == null || text.length() < LENGTH) return text;
        String out = text;
        for (String t : issued)
        {
            if (out.contains(t)) out = out.replace(t, t.substring(0, SHOWN) + "…");
        }
        return out;
    }
}
