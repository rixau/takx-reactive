package dev.atakreactive.takx.example;

import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectManager;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.spi.CDI;

import javax.swing.SwingUtilities;

/**
 * Test page helpers that act on TAKX directly, never through the bridge under test (#46): selecting a map item the way
 * TAKX's own UI does ({@link IMapObjectManager#setSelected}), so the page can check that {@code itemSelected}
 * arrives. The page compares what arrives with the uid it created itself, so nothing the bridge reports is used as
 * the expectation. Called from {@link ExampleChecksBridge} on the JavaFX thread; the TAKX call is queued to the EDT and
 * never waited on. A named public class (Jandex).
 */
public final class MapItemActions
{
    private MapItemActions()
    {
    }

    /** Queues the selection of the first map object with {@code uid} (null or '' deselects). */
    static void select(String uid)
    {
        SwingUtilities.invokeLater(new Select(uid));
    }

    /** The EDT task. A named class (Jandex). */
    static final class Select implements Runnable
    {
        private final String uid;

        Select(String uid)
        {
            this.uid = uid;
        }

        @Override
        public void run()
        {
            try
            {
                final Instance<IMapObjectManager> i = CDI.current().select(IMapObjectManager.class);
                if (!i.isResolvable())
                {
                    ExamplePlugin.log.warn("[example] selectMapItem: no IMapObjectManager");
                    return;
                }
                final IMapObjectManager m = i.get();
                if (uid == null || uid.isEmpty())
                {
                    m.setSelected(null);
                    return;
                }
                for (IMapObject o : m.getMapObjects())
                {
                    if (uid.equals(o.getUid()))
                    {
                        m.setSelected(o.getKey());
                        ExamplePlugin.log.info("[example] selectMapItem {} (key {})", uid, o.getKey());
                        return;
                    }
                }
                ExamplePlugin.log.info("[example] selectMapItem: no map object {}", uid);
            } catch (RuntimeException e)
            {
                ExamplePlugin.log.warn("[example] selectMapItem {} failed", uid, e);
            }
        }
    }
}
