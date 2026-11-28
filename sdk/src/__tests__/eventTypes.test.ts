import { describe, it, expectTypeOf, vi } from 'vitest';
import { on, off } from '../events';
import type { AtakEventMap, MapClickEvent, SelfLocation } from '../types';

// Compile-time checks (npm run typecheck); the bodies only run trivially.
describe('on/off typing', () => {
  it('types host events from AtakEventMap', () => {
    vi.spyOn(console, 'log').mockImplementation(() => {});
    const click = (e: MapClickEvent) => expectTypeOf(e).toEqualTypeOf<MapClickEvent>();
    on('mapClick', click);
    off('mapClick', click);
    on('selfLocationChanged', (l) => expectTypeOf(l).toEqualTypeOf<SelfLocation>());
    on('dropDownVisible', (v) => expectTypeOf(v).toEqualTypeOf<boolean>());

    // @ts-expect-error a host event's payload type is fixed by the map
    on('dropDownVisible', (_v: string) => {});
    // @ts-expect-error same for off
    off('mapClick', (_v: number) => {});
  });

  it('accepts a plugin event name with a caller-given payload type', () => {
    vi.spyOn(console, 'log').mockImplementation(() => {});
    // The example's form (example/web/src/checks/runner.ts).
    on<{ set: string; runId: string }>('run-checks', ({ set, runId }) => {
      expectTypeOf(set).toEqualTypeOf<string>();
      expectTypeOf(runId).toEqualTypeOf<string>();
    });
    on('my-event', (d) => expectTypeOf(d).toEqualTypeOf<unknown>());
    const h = (_d: number) => {};
    on<number>('my-number', h);
    off<number>('my-number', h);
  });

  it('has no Android-only or deferred events', () => {
    expectTypeOf<keyof AtakEventMap>().toEqualTypeOf<
      | 'selfLocationChanged'
      | 'mapClick'
      | 'mapLongPress'
      | 'itemSelected'
      | 'mapItemsChanged'
      | 'cotReceived'
      | 'dropDownVisible'
      | 'preferenceChanged'
    >();
  });
});
