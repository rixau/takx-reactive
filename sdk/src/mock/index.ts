import type { NativeBridge } from '../types';
import { coreMock } from './core';
import { locationMock } from './location';
import { markersMock } from './markers';
import { mapItemsMock } from './mapItems';
import { mapGroupsMock } from './mapGroups';
import { preferencesMock } from './preferences';
import { shapesMock } from './shapes';
import { cotMock } from './cot';
import { coordsMock } from './coords';
import { dropdownMock } from './dropdown';
import { hostEventsMock } from './hostEvents';

/**
 * Mock bridge for browser-only development and tests (no TAKX), used until the runtime injects `window._takx`.
 * Its version is `mock`, which the version check skips. One file per domain (the `NativeBridge` parts in
 * types/bridge.ts), so each domain ticket edits only its own; the type here fails the build if one is missing.
 */
export const mockBridge: NativeBridge = {
  ...coreMock,
  ...locationMock,
  ...markersMock,
  ...mapItemsMock,
  ...mapGroupsMock,
  ...preferencesMock,
  ...shapesMock,
  ...cotMock,
  ...coordsMock,
  ...dropdownMock,
  ...hostEventsMock,
};
