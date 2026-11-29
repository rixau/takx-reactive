package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CotBridge} (CoT send and receive; spec/contract/cot.yaml),
 * implemented by #49. Each method is a default method delegating to {@link CotDomain}
 * (docs/decisions/49-cot-send-receive.md).
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface CotBridge
{
    /** {@code startCotStream()}: counts this page's start; on 0 → 1 TAKX's CoT listener attaches and cotReceived flows. */
    default void startCotStream()
    {
        Domains.of(this).cot.startCotStream();
    }

    /** {@code stopCotStream()}: counts a stop (never below 0); at 0 the listener detaches and nothing more is sent. */
    default void stopCotStream()
    {
        Domains.of(this).cot.stopCotStream();
    }

    /** {@code sendCot(cotJson, dispatch)}: exactly {@code 'true'} (accepted) or an error string; nothing sent then. */
    default String sendCot(String cotJson, String dispatch)
    {
        return Domains.of(this).cot.sendCot(cotJson, dispatch);
    }

    /** {@code sendCotToContacts(cotJson, contactUidsJson)}: exactly {@code 'true'} (accepted) or an error string. */
    default String sendCotToContacts(String cotJson, String contactUidsJson)
    {
        return Domains.of(this).cot.sendCotToContacts(cotJson, contactUidsJson);
    }
}
