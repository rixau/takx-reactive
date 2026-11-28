import type { CotBridge } from '../types';
import { log } from './util';

export const cotMock: CotBridge = {
  startCotStream() {
    log('startCotStream');
  },
  stopCotStream() {
    log('stopCotStream');
  },
  sendCot(_cotJson: string, dispatch: string) {
    log('sendCot:', dispatch);
    return 'true';
  },
  sendCotToContacts(_cotJson: string, _contactUidsJson: string) {
    log('sendCotToContacts');
    return 'true';
  },
};
