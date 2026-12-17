package dev.atakreactive.takx.runtime;

import java.util.List;

/**
 * What the page can call on a bridge (#187): the names of its {@link BridgeMethod} methods. A plugin's unit test can
 * compare them with the page's declared contract, without a WebView.
 */
public final class BridgeMethods
{
    private BridgeMethods()
    {
    }

    /**
     * The JS-callable method names of a bridge of class {@code type}, sorted: what {@code window.<name>} will have.
     *
     * @throws IllegalArgumentException the class marks a method that can't be exposed (not public, static,
     *                                  overloaded, or with a type the page can't pass or receive); the message says
     *                                  which and why
     */
    public static List<String> exposedBy(Class<?> type)
    {
        return BridgeSurface.of(type).names();
    }
}
