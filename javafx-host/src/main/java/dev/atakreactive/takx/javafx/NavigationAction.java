package dev.atakreactive.takx.javafx;

/**
 * What a WebView is about to do, as WebKit's navigation policy asks it (#302, {@link NavigationDecider}). The host may
 * add actions in later levels (constants are only ever added, never removed or reordered); deciders must refuse any
 * action they don't recognise.
 */
public enum NavigationAction
{
    /** A navigation (link, {@code location}, {@code iframe} src, ...). */
    NAVIGATE,
    /** A server redirect. */
    REDIRECT,
    /** A form submit or resubmit. */
    SUBMIT,
    /** A new window ({@code target=_blank}, {@code window.open}). */
    NEW_WINDOW
}
