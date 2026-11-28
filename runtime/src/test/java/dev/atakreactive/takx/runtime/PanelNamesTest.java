package dev.atakreactive.takx.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PanelNamesTest
{
    @Test
    void livePanelsOfAPluginNeverShareAName()
    {
        assertEquals("web", PanelNames.acquire("names-a", "web"));
        assertEquals("web-2", PanelNames.acquire("names-a", "web"));
        assertEquals("web-3", PanelNames.acquire("names-a", "web"));
        assertEquals("web", PanelNames.acquire("names-b", "web"), "another plugin has its own names");
        PanelNames.release("names-a", "web-2");
        assertEquals("web-2", PanelNames.acquire("names-a", "web"), "a destroyed panel's name is free again");
        for (String n : new String[]{"web", "web-2", "web-3"}) PanelNames.release("names-a", n);
        PanelNames.release("names-b", "web");
    }

    @Test
    void defaultNameComesFromTheWebRoot()
    {
        assertEquals("web", PanelNames.fromWebRoot("web"));
        assertEquals("ui_main", PanelNames.fromWebRoot("UI/Main"));
    }
}
