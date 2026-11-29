package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CoreBridge} (spec/contract/core.yaml, #9): the version
 * handshake and event subscription. {@link TakxBridge} implements them itself; every other domain's methods are default
 * methods of its own interface ({@link LocationBridge}, ...; docs/decisions/44-bridge-split.md).
 */
public interface CoreBridge
{
    String getBridgeVersion();

    String getBridgeTakxVersion();

    String getRuntimeVersion();

    String getTakxVersion();

    void subscribe(String event);

    void unsubscribe(String event);
}
