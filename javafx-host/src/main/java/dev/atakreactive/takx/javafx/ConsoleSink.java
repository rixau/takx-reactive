package dev.atakreactive.takx.javafx;

import javafx.scene.web.WebView;

/**
 * Receives the console output of one WebView, as WebKit reports it (#302, {@link TakxJavaFx#routeConsole}). The text is
 * raw, exactly what the page logged: escaping, cutting, rate limits and redaction are the runtime copy's job.
 * <p>
 * Called on the JavaFX thread. Implemented by runtime copies, so this interface only ever gains {@code default}
 * methods.
 */
@FunctionalInterface
public interface ConsoleSink
{
    /**
     * One console message of {@code view}.
     *
     * @param message the message, raw (may hold line breaks and control characters, or be null)
     * @param line    the line number WebKit reports, 0 if none
     * @param source  the script's URL as WebKit reports it (may be null), raw
     */
    void message(WebView view, String message, int line, String source);
}
