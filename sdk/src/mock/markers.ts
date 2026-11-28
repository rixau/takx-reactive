import type { MarkersBridge } from '../types';
import { log, mockUid } from './util';

export const markersMock: MarkersBridge = {
  addMarker(optionsJson: string) {
    const uid = mockUid(optionsJson, 'mock');
    log('addMarker:', JSON.parse(optionsJson), '→ uid:', uid);
    return uid;
  },
  updateMarker(uid: string, optionsJson: string) {
    log('updateMarker:', uid, JSON.parse(optionsJson));
    return 'true';
  },
  removeMarker(uid: string) {
    log('removeMarker:', uid);
    return 'true';
  },
  setMarkerIcon(uid: string, optionsJson: string) {
    log('setMarkerIcon:', uid, JSON.parse(optionsJson));
    return 'true';
  },
};
