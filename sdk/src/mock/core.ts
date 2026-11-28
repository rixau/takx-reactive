import type { CoreBridge } from '../types';
import { log } from './util';

/** Versions are `mock`, which the version check skips. */
export const coreMock: CoreBridge = {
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
    log('subscribe:', eventName);
  },
  unsubscribe(eventName: string) {
    log('unsubscribe:', eventName);
  },
};
