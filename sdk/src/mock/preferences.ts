import type { PreferencesBridge } from '../types';
import { log } from './util';

/** Preferences persist in localStorage under `mock_pref_<key>`, as in atak-reactive's mock. */
export const preferencesMock: PreferencesBridge = {
  getPreference(key: string) {
    log('getPreference:', key);
    return localStorage.getItem('mock_pref_' + key) ?? 'null';
  },
  setPreference(key: string, value: string) {
    localStorage.setItem('mock_pref_' + key, value);
    log('setPreference:', key, value);
    return 'true';
  },
  removePreference(key: string) {
    localStorage.removeItem('mock_pref_' + key);
    log('removePreference:', key);
    return 'true';
  },
};
