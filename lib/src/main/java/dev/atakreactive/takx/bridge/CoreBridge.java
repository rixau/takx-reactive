package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CoreBridge} (spec/contract/core.yaml, #9): the version
 * handshake and event subscription. {@link TakxBridge} implements them itself; every other domain's methods are default
 * methods of its own interface ({@link LocationBridge}, ...; #44).
 */
public interface CoreBridge
{
    @BridgeMethod
    String getBridgeVersion();

    @BridgeMethod
    String getBridgeTakxVersion();

    @BridgeMethod
    String getRuntimeVersion();

    @BridgeMethod
    String getTakxVersion();

    @BridgeMethod
    void subscribe(String event);

    @BridgeMethod
    void unsubscribe(String event);
}
