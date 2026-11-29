package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.Json;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** itemSelected, mapClick, mapLongPress (#46; BHV-MI-29/30, BHV-HO-42) and marker icon URIs (BHV-MI-09). */
class MapItemsSelectionTest
{
    @Test
    void theSelectListenerRunsOnlyWhileAPageSubscribes() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        r.bridge.subscribe("itemSelected");
        r.bridge.subscribe("mapClick");
        r.settle();
        assertEquals(1, r.host.selectionListeners.size());
        r.bridge.unsubscribe("itemSelected");
        r.settle();
        assertEquals(1, r.host.selectionListeners.size(), "mapClick still wants it");
        r.bridge.unsubscribe("mapClick");
        r.settle();
        assertEquals(0, r.host.selectionListeners.size());
        r.bridge.subscribe("mapLongPress");
        r.settle();
        r.bridge.pageLoading("reload"); // clears subscriptions
        r.settle();
        assertEquals(0, r.host.selectionListeners.size());
        r.bridge.subscribe("itemSelected");
        r.settle();
        Edt.run(r.ctx::panelDestroyed);
        assertEquals(0, r.host.selectionListeners.size(), "destroy detaches");
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventsReachOnlyASubscribedPage() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final FakeMapItemsHost.State m = r.host.marker("m", 38.8977, -77.0365, "Rally point");
        final FakeMapItemsHost.State orphan = r.host.marker("orphan-1", Double.NaN, Double.NaN, null);
        orphan.type = "b-m-p-s-m";
        r.bridge.subscribe("itemSelected");
        r.bridge.subscribe("mapClick");
        r.settle();
        Edt.run(() -> {
            for (MapItemsHost.SelectionListener l : r.host.selectionListeners)
            {
                l.selected(m.proxy);
                l.selected(orphan.proxy);
                l.click(-33.8688, 151.2093);
                l.click(Double.NaN, 1); // no geographic point: dropped
                l.longPress(1, 2); // not subscribed
            }
        });
        final List<String> got = r.target.deliver();
        assertEquals(3, got.size(), got.toString());
        assertEquals(Map.of("uid", "m", "type", "a-u-G", "title", "Rally point", "lat", 38.8977, "lng", -77.0365),
                Json.parse(got.get(0).substring("itemSelected ".length())));
        assertEquals(Map.of("uid", "orphan-1", "type", "b-m-p-s-m", "title", ""),
                Json.parse(got.get(1).substring("itemSelected ".length())), "BHV-MI-30: title always, no NaN position");
        assertEquals("mapClick {\"lat\":-33.8688,\"lng\":151.2093}", got.get(2));
    }

    @Test
    void anEventBuiltBeforeAnUnsubscribeIsNotDelivered() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        r.bridge.subscribe("mapLongPress");
        r.settle();
        Edt.run(() -> r.host.selectionListeners.forEach(l -> l.longPress(1, 2)));
        r.bridge.unsubscribe("mapLongPress");
        assertEquals(List.of(), r.target.deliver());
    }

    @Test
    void noGlobeMeansNoListenerAndNoError() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        r.host.globeAvailable = false;
        r.bridge.subscribe("mapClick");
        r.settle();
        assertFalse(Edt.call(r.bridge.domains.mapItems::selectionAttached));
    }

    // --- icons

    @Test
    void assetUrisMapOntoThePluginsResources() throws Exception
    {
        final URI u = MarkerIcons.resolve("asset://icons/rally.png");
        assertNotNull(u);
        assertTrue(u.toString().endsWith("/icons/rally.png"));
        assertEquals(u, MarkerIcons.resolve("asset:///icons/rally.png"));
        assertNull(MarkerIcons.resolve("asset://icons/missing.png"));
        assertNull(MarkerIcons.resolve("asset://../secret.png"));
        assertNull(MarkerIcons.resolve("asset://"));
    }

    @Test
    void takxSchemesAreAcceptedOtherSchemesRefused() throws Exception
    {
        assertEquals(URI.create("shell:/icons/x.png"), MarkerIcons.resolve("shell:/icons/x.png"));
        assertEquals(URI.create("vfs:MapObjectIcons/x.png"), MarkerIcons.resolve("vfs:MapObjectIcons/x.png"));
        final Path f = Files.createTempFile("icon", ".png");
        try
        {
            assertEquals(f.toUri(), MarkerIcons.resolve(f.toUri().toString()));
        } finally
        {
            Files.delete(f);
        }
        assertNull(MarkerIcons.resolve(f.toUri().toString()), "a missing file");
        assertNull(MarkerIcons.resolve("http://example.com/x.png"));
        assertNull(MarkerIcons.resolve("not a uri"));
        assertNull(MarkerIcons.resolve(""));
        assertNull(MarkerIcons.resolve(null));
    }

    @Test
    void jarUrisMustOpen() throws Exception
    {
        final Path jar = Files.createTempFile("icons", ".jar");
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(Files.newOutputStream(jar)))
        {
            out.putNextEntry(new java.util.zip.ZipEntry("icons/a.png"));
            out.write(new byte[] {1, 2, 3});
            out.closeEntry();
        }
        try
        {
            assertNotNull(MarkerIcons.resolve("jar:" + jar.toUri() + "!/icons/a.png"));
            assertNull(MarkerIcons.resolve("jar:" + jar.toUri() + "!/icons/b.png"));
        } finally
        {
            Files.delete(jar);
        }
    }

    @Test
    void addMarkerAndUpdateMarkerHandleIcons() throws Exception
    {
        final MapItemsRig r = new MapItemsRig();
        final String uid = r.bridge.addMarker("{\"lat\":1,\"lng\":2,\"title\":\"t\",\"iconUri\":\"http://x/y.png\",\"iconColor\":-1}");
        r.settle();
        assertNull(r.host.state(uid).iconUri, "an unloadable icon on add: TAKX's icon for the type");
        assertEquals("false", r.bridge.updateMarker(uid, "{\"iconUri\":\"http://x/y.png\"}"));
        assertEquals("true", r.bridge.updateMarker(uid, "{\"iconUri\":\"asset://icons/rally.png\",\"iconColor\":4294901760}"));
        assertEquals("false", r.bridge.updateMarker(uid, "{\"iconColor\":\"red\"}"));
        r.settle();
        assertTrue(r.host.state(uid).iconUri.endsWith("icons/rally.png"));
    }
}
