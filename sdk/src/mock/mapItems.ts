import type { MapItemsBridge } from '../types';
import { log } from './util';

export const mapItemsMock: MapItemsBridge = {
  getMapItemsSnapshot() {
    log('getMapItemsSnapshot');
    return '[]';
  },
  getMapItem(uid: string) {
    log('getMapItem:', uid);
    return 'null';
  },
  getPluginMarkers() {
    log('getPluginMarkers');
    return '[]';
  },
  startMapItemStream() {
    log('startMapItemStream');
  },
  stopMapItemStream() {
    log('stopMapItemStream');
  },
  setItemMeta(uid: string, key: string, value: string) {
    log('setItemMeta:', uid, key, value);
    return 'true';
  },
  setItemMetaDouble(uid: string, key: string, value: number) {
    log('setItemMetaDouble:', uid, key, value);
    return 'true';
  },
  setItemMetaBool(uid: string, key: string, value: boolean) {
    log('setItemMetaBool:', uid, key, value);
    return 'true';
  },
  getItemMeta(uid: string, key: string) {
    log('getItemMeta:', uid, key);
    return 'null';
  },
};
