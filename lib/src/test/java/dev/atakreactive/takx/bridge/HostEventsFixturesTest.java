package dev.atakreactive.takx.bridge;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The host events domain (#51) against its golden fixtures. The domain only hands the page's calls to its panel's
 * port on the runtime's bus; the bus's rules (every {@code returns} of publishHostEvent.json, against the real
 * checks) are asserted by the runtime's {@code HostEventFixturesTest} on the same fixture files. Here: the domain
 * passes each call's arguments through unchanged, returns the bus's answer unchanged, and never throws into the page.
 */
class HostEventsFixturesTest
{
    /** Records calls; answers publish with {@code answer}. */
    static final class FakePort implements BridgeContext.HostEventPort
    {
        final List<String> calls = new ArrayList<>();
        String answer = "true";
        RuntimeException fail;

        @Override
        public String publish(String topic, String payloadJson)
        {
            calls.add("publish " + topic + " " + payloadJson);
            if (fail != null) throw fail;
            return answer;
        }

        @Override
        public void subscribe(String topic)
        {
            calls.add("subscribe " + topic);
            if (fail != null) throw fail;
        }

        @Override
        public void unsubscribe(String topic)
        {
            calls.add("unsubscribe " + topic);
            if (fail != null) throw fail;
        }
    }

    private static TakxBridge bridge(FakePort port)
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        b.ctx.hostEvents(port);
        return b;
    }

    @Test
    void publishHostEvent() throws Exception
    {
        final FakePort port = new FakePort();
        final TakxBridge b = bridge(port);
        Fixtures.run("methods/publishHostEvent.json", c -> {
            final List<?> args = (List<?>) c.get("args");
            final String topic = (String) args.get(0);
            final String payload = (String) Fixtures.wire(args.get(1));
            port.calls.clear();
            port.answer = (String) c.get("returns");
            Fixtures.assertWire(c.get("returns"), b.publishHostEvent(topic, payload));
            assertEquals(List.of("publish " + topic + " " + payload), port.calls);
        });
    }

    @Test
    void subscribeAndUnsubscribeHostEvent() throws Exception
    {
        final FakePort port = new FakePort();
        final TakxBridge b = bridge(port);
        Fixtures.run("methods/subscribeHostEvent.json", c -> {
            final String topic = (String) ((List<?>) c.get("args")).get(0);
            port.calls.clear();
            b.subscribeHostEvent(topic);
            assertEquals(List.of("subscribe " + topic), port.calls);
        });
        Fixtures.run("methods/unsubscribeHostEvent.json", c -> {
            final String topic = (String) ((List<?>) c.get("args")).get(0);
            port.calls.clear();
            b.unsubscribeHostEvent(topic);
            assertEquals(List.of("unsubscribe " + topic), port.calls);
        });
    }

    @Test
    void neverThrowsIntoThePage()
    {
        final FakePort port = new FakePort();
        port.fail = new IllegalStateException("publishHostEvent runs on the JavaFX thread");
        final TakxBridge b = bridge(port);
        assertEquals(HostEventsDomain.UNAVAILABLE, b.publishHostEvent("my-plugin/x", "1"));
        b.subscribeHostEvent("my-plugin/x");
        b.unsubscribeHostEvent("my-plugin/x");
        // Before a panel exists there is no bus to talk to.
        final TakxBridge none = new TakxBridge(() -> "5.8.0");
        assertEquals(HostEventsDomain.UNAVAILABLE, none.publishHostEvent("my-plugin/x", "1"));
        none.subscribeHostEvent("my-plugin/x");
    }

    /** {@code TakxBridge.emit} is the plugin's: it can't send on the runtime's {@code __takx} channels (#30). */
    @Test
    void emitRefusesTheReservedPrefix()
    {
        final TakxBridge b = new TakxBridge(() -> "5.8.0");
        b.ctx.attach("my-plugin", new FakeTarget());
        assertThrows(IllegalArgumentException.class, () -> b.emit("__takxHostEvent", "{\"payload\":1}"));
        assertThrows(IllegalArgumentException.class, () -> b.emit("__takxAnything", "null"));
        b.emit("takxHostEvent", "null"); // only the prefix is reserved
    }
}
