package dev.atakreactive.takx.javafx;

/**
 * What a WebView is about to do, as WebKit's navigation policy asks it (#302, {@link NavigationDecider}). Constants
 * are only ever added; a decider treats one it doesn't know as a navigation it refuses.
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
