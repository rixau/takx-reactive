package dev.atakreactive.takx.runtimecopies;

import java.util.List;

/**
 * What {@code RuntimeCopiesFxTest} asks of one runtime copy (#304): the probe ({@code runtime.CopyProbe}) is defined,
 * with every runtime class, by the copy's own class loader, and this interface by the test's, so only JDK types cross.
 * Each method waits at most a few seconds and never on the EDT or the JavaFX thread from inside them.
 */
public interface CopyControl
{
    /** The package the copy's runtime classes are in, and their loader's name. */
    String describe();

    /** On the EDT: builds a panel of {@code owner} on the test's {@code copiesweb} page; returns its host problem or null. */
    String openPanel(String owner) throws Exception;

    /** The panel's page origin, or null (a host-problem panel has none). */
    String origin();

    /** Console lines this copy's panel got, {@code owner/panel|message}. */
    List<String> consoleLines();

    /** On the JavaFX thread: runs {@code script} in the panel's page and returns the result as a string. */
    String runScript(String script) throws Exception;

    /** On the EDT: destroys the panel. */
    void destroyPanel() throws Exception;

    /** How often this copy initialised itself. */
    int copyInits();

    /** Open panels in the whole JVM, as this copy's runtime reports them. */
    int openPanelsEverywhere();

    /** On the JavaFX thread: the text of the element {@code id} of the panel's WebView document, or null. */
    String documentText(String id) throws Exception;

    /** On the EDT: the text of the panel's Swing component named {@code name}, or null. */
    String swingText(String name) throws Exception;
}
