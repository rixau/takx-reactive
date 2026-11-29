package dev.atakreactive.takx.bridge;

/**
 * The page-facing methods of {@code bridge.ts}'s {@code CoordsBridge}: TAKX's coordinate display format
 * (conversions are pure TypeScript, docs/decisions/28-coordinates-in-typescript.md; spec/contract/coords.yaml),
 * implemented by #45 in {@link CoordsDomain}.
 * <p>
 * Public only because WebKit calls methods declared in public types; only {@link TakxBridge} implements it
 * (docs/decisions/44-bridge-split.md).
 */
public interface CoordsBridge
{
    /** {@code 'dd'}, {@code 'dm'}, {@code 'dms'} or {@code 'mgrs'} from TAKX's preference; {@code 'dd'} otherwise (BHV-GE-29). */
    default String getCoordinateFormat()
    {
        return Domains.of(this).coords.getCoordinateFormat();
    }
}
