package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CotBridge} (CoT send and receive; spec/contract/cot.yaml),
 * implemented by #49. Each method is a default method delegating to {@link CotDomain}
 * (#49).
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface CotBridge
{
    /** {@code startCotStream()}: counts this page's start; on 0 → 1 TAKX's CoT listener attaches and cotReceived flows. */
    @BridgeMethod
    default void startCotStream()
    {
        Domains.of(this).cot.startCotStream();
    }

    /** {@code stopCotStream()}: counts a stop (never below 0); at 0 the listener detaches and nothing more is sent. */
    @BridgeMethod
    default void stopCotStream()
    {
        Domains.of(this).cot.stopCotStream();
    }

    /** {@code sendCot(cotJson, dispatch)}: exactly {@code 'true'} (accepted) or an error string; nothing sent then. */
    @BridgeMethod
    default String sendCot(String cotJson, String dispatch)
    {
        return Domains.of(this).cot.sendCot(cotJson, dispatch);
    }

    /** {@code sendCotToContacts(cotJson, contactUidsJson)}: exactly {@code 'true'} (accepted) or an error string. */
    @BridgeMethod
    default String sendCotToContacts(String cotJson, String contactUidsJson)
    {
        return Domains.of(this).cot.sendCotToContacts(cotJson, contactUidsJson);
    }
}
