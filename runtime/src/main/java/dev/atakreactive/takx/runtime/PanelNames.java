package dev.atakreactive.takx.runtime;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Gives each live panel a name that is unique within its plugin, for its console tag ({@code owner/panel}). The
 * requested name (default: the web root) is used as is if no live panel of the plugin has it, otherwise
 * {@code -2}, {@code -3}, ... is appended. A destroyed panel's name is free again. Any thread.
 */
final class PanelNames
{
    private static final Set<String> live = new HashSet<>(); // "owner/name"

    private PanelNames()
    {
    }

    /** The default panel name for a web root: lower case, {@code /} as {@code _}, at most 64 characters. */
    static String fromWebRoot(String webRoot)
    {
        final String n = webRoot.toLowerCase(Locale.ROOT).replace('/', '_');
        return n.length() > 64 ? n.substring(0, 64) : n;
    }

    /** Reserves a unique name for a new panel of {@code owner} and returns it. */
    static synchronized String acquire(String owner, String requested)
    {
        String name = requested;
        for (int i = 2; !live.add(owner + "/" + name); i++)
        {
            name = requested + "-" + i;
        }
        return name;
    }

    /** Frees a name {@link #acquire} returned. */
    static synchronized void release(String owner, String name)
    {
        live.remove(owner + "/" + name);
    }
}
