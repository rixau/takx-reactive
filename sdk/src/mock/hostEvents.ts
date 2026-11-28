import type { HostEventsBridge } from '../types';
import { log } from './util';

/** Placeholder from #25; #30 makes it loop published events back to the page. */
export const hostEventsMock: HostEventsBridge = {
  publishHostEvent(topic: string, payloadJson: string) {
    log('publishHostEvent:', topic, payloadJson);
    return 'true';
  },
  subscribeHostEvent(topic: string) {
    log('subscribeHostEvent:', topic);
  },
  unsubscribeHostEvent(topic: string) {
    log('unsubscribeHostEvent:', topic);
  },
};
