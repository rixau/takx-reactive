// The coordinate display preference as formatting and the hook use it (#28).
import type { CoordinateFormat } from '../types/coords';
import { callBridgeOr } from '../bridge/native';

/** The default when TAKX can't report its preference (bridge without the method, or not injected yet). */
export const DEFAULT_COORDINATE_FORMAT: CoordinateFormat = 'dd';

const FORMATS: readonly string[] = ['dd', 'dm', 'dms', 'mgrs', 'utm'] satisfies CoordinateFormat[];

/** One of the five formats; anything else (unset, unknown, wrong case) reads as `'dd'`, as ATAK's formatter does. */
export function asFormat(raw: unknown): CoordinateFormat {
  return typeof raw === 'string' && FORMATS.includes(raw) ? (raw as CoordinateFormat) : DEFAULT_COORDINATE_FORMAT;
}

/** The preference, or `'dd'` (with one console warning) when the bridge can't answer. Never throws a bridge error. */
export function readCoordinateFormat(): CoordinateFormat {
  return asFormat(callBridgeOr(DEFAULT_COORDINATE_FORMAT, 'getCoordinateFormat'));
}
