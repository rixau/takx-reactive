import type { LocationBridge } from '../types';
import { log } from './util';

export const locationMock: LocationBridge = {
  getSelfLocation() {
    return JSON.stringify({ lat: 38.8977, lng: -77.0365, alt: 15.0, bearing: 45.0, speed: 0.0 });
  },
  getMapCenter() {
    return JSON.stringify({ lat: 38.8977, lng: -77.0365 });
  },
  panTo(lat: number, lng: number, zoom: number) {
    log('panTo:', { lat, lng, zoom });
  },
};
