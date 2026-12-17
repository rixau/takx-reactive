package dev.atakreactive.takx.fixture.arsenal;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;

/**
 * Requests to the fake API with the session attached, bounded by timeouts (a short request runs on the JavaFX thread,
 * #147's workaround). {@link HttpURLConnection}, as the store plugin uses: {@code java.base} only. Never a proxy: the
 * API is on loopback.
 */
class ApiClient // not final: IconRouteTest counts its requests
{
    static final int CONNECT_TIMEOUT_MS = 2_000;
    static final int READ_TIMEOUT_MS = 8_000;

    /** One response: status, content type and body bytes. */
    record Response(int status, String type, byte[] body)
    {
        String text()
        {
            return new String(body, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private final String base;
    private final AuthState auth;

    ApiClient(String base, AuthState auth)
    {
        this.base = base;
        this.auth = auth;
    }

    /** {@code path} must start with {@code /}: the client only ever talks to its own API. */
    Response send(String method, String path, int readTimeoutMs) throws IOException
    {
        if (path == null || !path.startsWith("/") || path.startsWith("//"))
            throw new IOException("not an API path: " + path);
        final HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection(Proxy.NO_PROXY);
        try
        {
            c.setRequestMethod(method);
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            final String token = auth.token();
            if (token != null) c.setRequestProperty("Authorization", "Bearer " + token);
            if ("POST".equals(method))
            {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(0);
                c.getOutputStream().close();
            }
            final int status = c.getResponseCode();
            final InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
            final byte[] body = in == null ? new byte[0] : readAll(in);
            return new Response(status, c.getContentType(), body);
        } finally
        {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException
    {
        try (in)
        {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }
}
