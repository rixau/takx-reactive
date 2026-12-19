package dev.atakreactive.takx.javafx;

/**
 * A runtime copy's navigation policy for one WebView (#302, {@link TakxJavaFx#installNavigationPolicy}). The host puts
 * WebKit's policy hook in place (a JavaFX internal); the decision stays here, in the runtime copy.
 * <p>
 * <b>A decider must refuse any {@link NavigationAction} it doesn't recognise:</b> the host may add actions in later
 * levels, and a runtime built against an earlier level then sees one it has no rule for.
 * <p>
 * Called on the JavaFX thread, before the request is sent. Implemented by runtime copies, so this interface only ever
 * gains {@code default} methods.
 */
@FunctionalInterface
public interface NavigationDecider
{
    /**
     * Whether to allow it. Refuse an {@code action} this decider doesn't recognise. A decider that throws refuses
     * (the host logs it).
     *
     * @param action    what the page is about to do
     * @param url       the target URL ({@code URL.toExternalForm()}), or null if WebKit gives none
     * @param mainFrame true if the frame asking is the page's main frame (so a navigation, redirect or submit would
     *                  replace the page itself), or if that can't be told; false for any other frame
     */
    boolean permit(NavigationAction action, String url, boolean mainFrame);
}
