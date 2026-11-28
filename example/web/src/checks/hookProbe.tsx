// The hooks the Test page checks (#32) assert on, rendered in a hidden React root of their own so the checks run the
// same whichever page is on screen (and headlessly). Checks change what the hooks track through setProbeInput (state,
// via useSyncExternalStore, so every change re-renders) and wait on `probe` with waitFor. Nothing here is keyed on a
// ref: rixau/atak-reactive#80 was effects keyed on `phase.current`, which never re-ran.
import { useEffect, useSyncExternalStore } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import {
  useCoordinateFormat,
  useCotStream,
  useDropdownVisible,
  useHostEvent,
  useMapGroups,
  useMapItem,
  useMapItems,
  usePluginMarkers,
  usePreference,
  useSelfLocation,
  type CotEventData,
  type HostEvent,
  type MapGroupData,
  type MapItemData,
  type SelfLocation,
} from '@takx-reactive/sdk';

export interface ProbeInput {
  /** uid for useMapItem ('' tracks nothing, as atak-reactive's page starts). */
  trackUid: string;
  prefKey: string;
  hostTopic: string;
}

/** What the hooks returned at the probe's latest commit. */
export interface ProbeSnapshot {
  commits: number;
  input: ProbeInput;
  items: MapItemData[];
  item: MapItemData | null;
  groups: MapGroupData[];
  pluginMarkers: MapItemData[];
  self: SelfLocation | null;
  coordFormat: string;
  visible: boolean;
  cot: CotEventData[];
  pref: string | null;
  setPref: (value: string) => void;
  hostEvent: HostEvent | null;
}

let input: ProbeInput = { trackUid: '', prefKey: 'takx-reactive.test-page.hook', hostTopic: 'takx-reactive-example/test-page/hook' };
const inputListeners = new Set<() => void>();

export function setProbeInput(change: Partial<ProbeInput>): void {
  input = { ...input, ...change };
  for (const fn of inputListeners) fn();
}

function subscribeInput(fn: () => void): () => void {
  inputListeners.add(fn);
  return () => inputListeners.delete(fn);
}

/** Null until the probe has committed once. */
let probe: ProbeSnapshot | null = null;

export function probeNow(): ProbeSnapshot | null {
  return probe;
}

function HookProbe() {
  const current = useSyncExternalStore(subscribeInput, () => input);
  const items = useMapItems();
  const item = useMapItem(current.trackUid);
  const groups = useMapGroups();
  const pluginMarkers = usePluginMarkers();
  const self = useSelfLocation();
  const coordFormat = useCoordinateFormat();
  const visible = useDropdownVisible();
  const cot = useCotStream();
  const [pref, setPref] = usePreference(current.prefKey);
  const hostEvent = useHostEvent(current.hostTopic);

  // After every commit: the checks read what the hooks returned, never what a render was about to show.
  useEffect(() => {
    probe = {
      commits: (probe?.commits ?? 0) + 1,
      input: current,
      items,
      item,
      groups,
      pluginMarkers,
      self,
      coordFormat,
      visible,
      cot,
      pref,
      setPref,
      hostEvent,
    };
  });
  return null;
}

let root: Root | null = null;
let host: HTMLElement | null = null;

export function mountProbe(): void {
  if (root) return;
  host = document.createElement('div');
  host.id = 'test-page-hook-probe';
  host.hidden = true;
  document.body.appendChild(host);
  root = createRoot(host);
  root.render(<HookProbe />);
}

export function unmountProbe(): void {
  root?.unmount();
  host?.remove();
  root = null;
  host = null;
  probe = null;
}

function VisibilityProbe({ onValue }: { onValue: (v: boolean) => void }) {
  const v = useDropdownVisible();
  useEffect(() => {
    onValue(v);
  });
  return null;
}

/**
 * Mounts a fresh component using only useDropdownVisible, so a check can see the hook's seed (the first read of
 * window._takxPanel) rather than a value an older mount already holds. Calls `onValue` after every commit.
 */
export function mountVisibilityProbe(onValue: (v: boolean) => void): () => void {
  const el = document.createElement('div');
  el.hidden = true;
  document.body.appendChild(el);
  const r = createRoot(el);
  r.render(<VisibilityProbe onValue={onValue} />);
  return () => {
    r.unmount();
    el.remove();
  };
}
