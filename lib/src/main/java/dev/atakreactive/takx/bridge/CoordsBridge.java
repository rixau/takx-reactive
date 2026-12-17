package dev.atakreactive.takx.bridge;

import dev.atakreactive.takx.runtime.BridgeMethod;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CoordsBridge}: TAKX's coordinate display format
 * (conversions are pure TypeScript, #28; spec/contract/coords.yaml),
 * implemented by #45 in {@link CoordsDomain}.
 * <p>
 * Public so the runtime can call its {@code @BridgeMethod} methods, the only ones the page sees (#187); only {@link TakxBridge} implements it
 * (#44).
 */
public interface CoordsBridge
{
    /** {@code 'dd'}, {@code 'dm'}, {@code 'dms'} or {@code 'mgrs'} from TAKX's preference; {@code 'dd'} otherwise (BHV-GE-29). */
    @BridgeMethod
    default String getCoordinateFormat()
    {
        return Domains.of(this).coords.getCoordinateFormat();
    }
}
