package dev.atakreactive.takx.fixture.arsenal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The registry stand-in: a tiny HTTP/1.0 server on {@code 127.0.0.1}, in TAKX's own process (an isolated TAKX session
 * runs with the network off, loopback only). Plain {@link ServerSocket}, so it needs nothing beyond {@code java.base}.
 *
 * <ul>
 *   <li>{@code GET /ping}: {@code {"ok":true}} at once.</li>
 *   <li>{@code GET /slow?ms=N}: answers after N ms (at most 5000), {@code {"slow":N}}.</li>
 *   <li>{@code POST /login?ms=N}: a session token after N ms, as a sign-in completes long after it started.</li>
 *   <li>{@code GET /me}, {@code GET /icon.png}: need {@code Authorization: Bearer <token>}, else 401.</li>
 * </ul>
 */
final class FakeApi implements AutoCloseable
{
    static final String TOKEN = "fixture-session-token";
    static final String USER = "fixture-user";
    /** A 4x4 opaque PNG, red. */
    static final byte[] ICON = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAEElEQVR4nGP4z8AARwzEcQCukw/x0F8jngAAAABJRU5ErkJggg==");
    private static final int MAX_DELAY_MS = 5_000;

    private final ServerSocket server;
    private final ExecutorService handlers;
    private volatile boolean closed;

    private FakeApi(ServerSocket server)
    {
        this.server = server;
        this.handlers = Executors.newCachedThreadPool(r -> {
            final Thread t = new Thread(r, "arsenal-shaped-fake-api");
            t.setDaemon(true);
            return t;
        });
    }

    static FakeApi start() throws IOException
    {
        final ServerSocket s = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
        final FakeApi api = new FakeApi(s);
        final Thread accept = new Thread(api::acceptLoop, "arsenal-shaped-fake-api-accept");
        accept.setDaemon(true);
        accept.start();
        return api;
    }

    String baseUrl()
    {
        return "http://127.0.0.1:" + server.getLocalPort();
    }

    private void acceptLoop()
    {
        while (!closed)
        {
            try
            {
                final Socket c = server.accept();
                handlers.execute(() -> handle(c));
            } catch (SocketException e)
            {
                if (!closed) ArsenalShapedPlugin.log.warn("[arsenal-shaped] fake API accept failed", e);
                return;
            } catch (IOException | RuntimeException e)
            {
                if (!closed) ArsenalShapedPlugin.log.warn("[arsenal-shaped] fake API accept failed", e);
            }
        }
    }

    private void handle(Socket c)
    {
        try (c)
        {
            c.setSoTimeout(5_000);
            final BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1));
            final String requestLine = in.readLine();
            if (requestLine == null) return;
            String auth = null;
            for (String h = in.readLine(); h != null && !h.isEmpty(); h = in.readLine())
            {
                final int colon = h.indexOf(':');
                if (colon > 0 && h.substring(0, colon).trim().equalsIgnoreCase("Authorization"))
                    auth = h.substring(colon + 1).trim();
            }
            final String[] parts = requestLine.split(" ");
            if (parts.length < 2)
            {
                respond(c.getOutputStream(), 400, "application/json", json("{\"error\":\"bad request\"}"));
                return;
            }
            route(parts[0], parts[1], auth, c.getOutputStream());
        } catch (IOException e)
        {
            if (!closed) ArsenalShapedPlugin.log.debug("[arsenal-shaped] fake API connection: {}", e.toString());
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }

    private void route(String method, String target, String auth, OutputStream out) throws IOException, InterruptedException
    {
        final int q = target.indexOf('?');
        final String path = q < 0 ? target : target.substring(0, q);
        final int delay = q < 0 ? 0 : delay(target.substring(q + 1));
        final boolean authorized = ("Bearer " + TOKEN).equals(auth);
        switch (method + " " + path)
        {
            case "GET /ping" -> respond(out, 200, "application/json", json("{\"ok\":true}"));
            case "GET /slow" -> {
                Thread.sleep(delay);
                respond(out, 200, "application/json", json("{\"slow\":" + delay + "}"));
            }
            case "POST /login" -> {
                Thread.sleep(delay);
                respond(out, 200, "application/json", json("{\"token\":\"" + TOKEN + "\",\"user\":\"" + USER + "\"}"));
            }
            case "GET /me" -> {
                if (authorized) respond(out, 200, "application/json", json("{\"user\":\"" + USER + "\"}"));
                else respond(out, 401, "application/json", json("{\"error\":\"unauthorized\"}"));
            }
            case "GET /icon.png" -> {
                if (authorized) respond(out, 200, "image/png", ICON);
                else respond(out, 401, "application/json", json("{\"error\":\"unauthorized\"}"));
            }
            default -> respond(out, 404, "application/json", json("{\"error\":\"not found\"}"));
        }
    }

    /** {@code ms=N} from a query string, clamped to [0, 5000]. */
    static int delay(String query)
    {
        for (String kv : query.split("&"))
        {
            if (kv.startsWith("ms="))
            {
                try
                {
                    return Math.max(0, Math.min(MAX_DELAY_MS, Integer.parseInt(kv.substring(3))));
                } catch (NumberFormatException e)
                {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static byte[] json(String s)
    {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void respond(OutputStream out, int status, String type, byte[] body) throws IOException
    {
        final String head = "HTTP/1.0 " + status + " X\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    @Override
    public void close()
    {
        closed = true;
        try
        {
            server.close();
        } catch (IOException ignored)
        {
            // closing anyway
        }
        handlers.shutdownNow();
        try
        {
            handlers.awaitTermination(1, TimeUnit.SECONDS);
        } catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
        }
    }
}
