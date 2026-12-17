package dev.atakreactive.takx.runtime;

import java.util.Locale;
import java.util.Objects;

/**
 * A {@link RouteHandler}'s answer (#227): a status, a content type and the body, nothing else. A handler can't set
 * headers: every response carries the asset server's own ({@code Content-Security-Policy}, a stricter one than the
 * page's, {@code Referrer-Policy: no-referrer}, {@code X-Content-Type-Options: nosniff} and
 * {@code Cache-Control: no-cache}), and can't redirect.
 * <ul>
 *   <li>Status: {@code 200}–{@code 299} or {@code 400}–{@code 599}. A {@code 3xx} (a redirect) or {@code 1xx} is
 *   refused.</li>
 *   <li>Content type: printable ASCII ({@code image/png}, {@code application/json; charset=utf-8}), at most 255
 *   characters. A JavaScript or WebAssembly type ({@code text/javascript}, {@code application/wasm}, ...) is refused:
 *   a route never serves code the page could run.</li>
 *   <li>Body: at most {@link ReactivePanel#MAX_ROUTE_BODY_BYTES} bytes. Sent as given, without a copy; don't change
 *   the array afterwards.</li>
 * </ul>
 * A refused value throws {@link IllegalArgumentException} here; thrown from a handler, the page gets {@code 500} and
 * the error is logged.
 */
public final class RouteResponse
{
    private static final byte[] EMPTY = new byte[0];
    private static final int MAX_CONTENT_TYPE = 255;

    private final int status;
    private final String contentType;
    private final byte[] body;

    private RouteResponse(int status, String contentType, byte[] body)
    {
        this.status = checkStatus(status);
        this.contentType = checkContentType(contentType);
        this.body = body == null ? EMPTY : body;
        if (this.body.length > ReactivePanel.MAX_ROUTE_BODY_BYTES)
        {
            throw new IllegalArgumentException("route response body is " + this.body.length + " bytes; at most "
                    + ReactivePanel.MAX_ROUTE_BODY_BYTES);
        }
    }

    /** {@code 200} with {@code body} (null: empty) of type {@code contentType}. */
    public static RouteResponse ok(String contentType, byte[] body)
    {
        return new RouteResponse(200, contentType, body);
    }

    /** Any allowed status with a body (null: empty). */
    public static RouteResponse of(int status, String contentType, byte[] body)
    {
        return new RouteResponse(status, contentType, body);
    }

    /** {@code status} with a short plain-text body, for errors ({@code 404}, {@code 502}, ...). */
    public static RouteResponse text(int status, String message)
    {
        return new RouteResponse(status, "text/plain; charset=utf-8",
                Objects.requireNonNull(message, "message").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** {@code 404}, the same as a handler returning null. */
    public static RouteResponse notFound()
    {
        return text(404, "not found");
    }

    public int status()
    {
        return status;
    }

    public String contentType()
    {
        return contentType;
    }

    /** The body itself (not a copy). */
    byte[] body()
    {
        return body;
    }

    /** The body's length in bytes. */
    public int length()
    {
        return body.length;
    }

    private static int checkStatus(int status)
    {
        if ((status >= 200 && status <= 299) || (status >= 400 && status <= 599)) return status;
        throw new IllegalArgumentException("route response status " + status + " is not allowed (2xx, 4xx or 5xx; "
                + "a route can't redirect)");
    }

    static String checkContentType(String type)
    {
        if (type == null || type.isBlank()) throw new IllegalArgumentException("route response needs a content type");
        if (type.length() > MAX_CONTENT_TYPE)
        {
            throw new IllegalArgumentException("route response content type is longer than " + MAX_CONTENT_TYPE);
        }
        for (int i = 0; i < type.length(); i++)
        {
            final char c = type.charAt(i);
            if (c < 0x20 || c > 0x7e)
            {
                throw new IllegalArgumentException("route response content type has a control or non-ASCII character");
            }
        }
        final int semi = type.indexOf(';');
        final String media = (semi < 0 ? type : type.substring(0, semi)).trim().toLowerCase(Locale.ROOT);
        if (media.contains("javascript") || media.contains("ecmascript") || media.contains("jscript")
                || media.contains("livescript") || media.equals("application/wasm"))
        {
            throw new IllegalArgumentException("a route can't serve code: content type " + media + " is refused");
        }
        return type;
    }
}
