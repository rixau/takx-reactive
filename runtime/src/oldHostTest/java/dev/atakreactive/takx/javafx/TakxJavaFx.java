package dev.atakreactive.takx.javafx;

import javafx.application.Platform;
import javafx.embed.swing.JFXPanel;

/**
 * A stand-in for a JavaFX host at API level 1 (#304): only the level-1 calls a runtime may make before it checks the
 * level. RuntimeCopiesFxTest loads it, in place of the real host, into the class loader of one runtime copy, with every
 * other host class hidden, to show the "JavaFX host too old" page. Never in a jar.
 */
public final class TakxJavaFx
{
    private TakxJavaFx()
    {
    }

    public static int apiLevel()
    {
        return 1;
    }

    public static String hostVersion()
    {
        return "1.0.0-level1-stub";
    }

    public static String openJfxVersion()
    {
        return System.getProperty("javafx.version");
    }

    public static void ensureInitialized()
    {
        Platform.setImplicitExit(false);
    }

    public static JFXPanel newJfxPanel()
    {
        ensureInitialized();
        return new JFXPanel();
    }
}
