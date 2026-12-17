import type { MapItemData, CotEventData } from '../types';

let counter = 0;

export function makeMapItem(overrides?: Partial<MapItemData>): MapItemData {
  counter++;
  return {
    uid: `item-${counter}`,
    type: 'a-f-G',
    title: `Item ${counter}`,
    lat: 38.8977,
    lng: -77.0365,
    alt: 15,
    visible: true,
    group: 'Cursor on Target',
    callsign: '',
    team: '',
    speed: 0,
    bearing: 0,
    remarks: '',
    how: 'h-g-i-g-o',
    editable: true,
    movable: true,
    iconUri: null,
    ...overrides,
  };
}

export function makeCotEvent(overrides?: Partial<CotEventData>): CotEventData {
  counter++;
  return {
    uid: `cot-${counter}`,
    type: 'a-f-G-U-C',
    lat: 38.8977,
    lng: -77.0365,
    alt: 15,
    how: 'm-g',
    time: Date.now(),
    stale: Date.now() + 300000,
    callsign: `UNIT-${counter}`,
    team: 'Cyan',
    detail: {},
    ...overrides,
  };
}

export function makeShapeItem(overrides?: Partial<MapItemData>): MapItemData {
  counter++;
  return {
    uid: `shape-${counter}`,
    type: 'u-d-f',
    title: `Shape ${counter}`,
    lat: 38.8977,
    lng: -77.0365,
    alt: null,
    visible: true,
    group: 'Drawing Objects',
    callsign: '',
    team: '',
    speed: 0,
    bearing: 0,
    remarks: '',
    how: 'h-g-i-g-o',
    editable: true,
    movable: true,
    iconUri: null,
    points: [
      { lat: 38.897, lng: -77.036 },
      { lat: 38.898, lng: -77.035 },
      { lat: 38.897, lng: -77.034 },
    ],
    closed: true,
    strokeColor: '#FFFF0000',
    fillColor: '#3300FF00',
    strokeWeight: 2,
    ...overrides,
  };
}

export function makeCircleItem(overrides?: Partial<MapItemData>): MapItemData {
  counter++;
  return {
    uid: `circle-${counter}`,
    type: 'u-d-c-c',
    title: `Circle ${counter}`,
    lat: 38.8977,
    lng: -77.0365,
    alt: null,
    visible: true,
    group: 'Drawing Objects',
    callsign: '',
    team: '',
    speed: 0,
    bearing: 0,
    remarks: '',
    how: 'h-g-i-g-o',
    editable: true,
    movable: true,
    iconUri: null,
    radius: 1000,
    rings: 1,
    strokeColor: '#FFFF0000',
    fillColor: '#33000000',
    ...overrides,
  };
}

/**
 * Emit an event the way the runtime does (BridgeInjector.emitScript, #185): a `takx:<name>` CustomEvent on window,
 * then the page's own `window.__atakBridge.emit` if it has one that isn't a channel shim.
 */
export function emitFromNative(event: string, data: unknown) {
  window.dispatchEvent(new CustomEvent('takx:' + event, { detail: data }));
  const b = window.__atakBridge;
  if (b && typeof b.emit === 'function' && b._takxShim !== true) {
    window.__takxDelivering = event;
    try {
      b.emit(event, data);
    } finally {
      delete window.__takxDelivering;
    }
  }
}

// Every takx:<name> listener the SDK adds to the shared jsdom window, so a test that loads a fresh SDK (as on a new
// page) can drop the ones earlier module instances left behind; in a WebView a new page has a new window.
const channelListeners: [string, EventListenerOrEventListenerObject][] = [];
const addListener = window.addEventListener.bind(window);
window.addEventListener = ((type: string, fn: EventListenerOrEventListenerObject | null, opts?: unknown) => {
  if (type.startsWith('takx:') && fn) channelListeners.push([type, fn]);
  if (fn) addListener(type, fn, opts as AddEventListenerOptions);
}) as typeof window.addEventListener;

/** Removes every takx:<name> listener added so far: call before importing a fresh SDK. */
export function dropChannelListeners(): void {
  for (const [type, fn] of channelListeners.splice(0)) window.removeEventListener(type, fn);
}
