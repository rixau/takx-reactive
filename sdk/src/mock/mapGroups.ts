import type { MapGroupsBridge } from '../types';
import { log } from './util';

export const mapGroupsMock: MapGroupsBridge = {
  getMapGroups() {
    log('getMapGroups');
    return '[]';
  },
  createMapGroup(name: string, parentName: string) {
    log('createMapGroup:', name, parentName || '(root)');
    return 'true';
  },
  removeMapGroup(name: string) {
    log('removeMapGroup:', name);
    return 'true';
  },
  setGroupVisible(name: string, visible: string) {
    log('setGroupVisible:', name, visible);
    return 'true';
  },
};
