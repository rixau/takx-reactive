import type { NativeBridge } from './types';

/** Mock bridge for browser-only development (no TAKX). Its version is `mock`, which the version check skips. */
export const mockBridge: NativeBridge = {
  getBridgeVersion() {
    return 'mock';
  },
  getBridgeTakxVersion() {
    return 'mock';
  },
  getRuntimeVersion() {
    return 'mock';
  },
  getTakxVersion() {
    return 'mock';
  },
  subscribe(eventName: string) {
    console.log('[takx mock] subscribe:', eventName);
  },
  unsubscribe(eventName: string) {
    console.log('[takx mock] unsubscribe:', eventName);
  },
};
