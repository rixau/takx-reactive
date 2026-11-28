import { beforeEach } from 'vitest';
import type { NativeBridge } from '../types';

export function createMockBridge(overrides?: Partial<NativeBridge>): NativeBridge {
  return {
    getBridgeVersion: () => 'test',
    getBridgeTakxVersion: () => '5.8.0',
    getRuntimeVersion: () => 'test',
    getTakxVersion: () => '5.8.0',
    subscribe: () => {},
    unsubscribe: () => {},
    ...overrides,
  };
}

beforeEach(() => {
  delete window._takx;
});
