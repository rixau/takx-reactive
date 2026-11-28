import type { HostEventsBridge } from '../types';
import {
  HOST_EVENT_CHANNEL,
  HOST_NAMESPACE,
  MAX_PAYLOAD_BYTES,
  MAX_PUBLISHES_PER_SECOND,
  checkTopic,
  namespaceOf,
  utf8Length,
} from '../bridge/hostEventRules';
import { log } from './util';

/** The plugin id and panel name the mock stamps on events (outside TAKX the page has no plugin id). */
export const MOCK_SENDER = 'mock';

const subscribed = new Set<string>();
let windowStart = 0;
let windowCount = 0;

function refuse(topic: string, why: string): string {
  log(`publishHostEvent ${topic} refused: ${why}`);
  return 'false';
}

/**
 * Loops published events back to this page, as the runtime does for a single panel: only topics the page has
 * subscribed to, delivered on a later task (never inside `publishHostEvent`), with the runtime's checks (topic,
 * `takx/` namespace, valid JSON, size, rate). It can't check namespace ownership: outside TAKX there's no plugin id,
 * so every namespace counts as the page's own. docs/decisions/30-host-event-bus.md.
 */
export const hostEventsMock: HostEventsBridge = {
  publishHostEvent(topic: string, payloadJson: string) {
    log('publishHostEvent:', topic, payloadJson);
    try {
      checkTopic(topic);
    } catch {
      return refuse(topic, 'invalid topic');
    }
    if (namespaceOf(topic) === HOST_NAMESPACE) return refuse(topic, `'${HOST_NAMESPACE}/' is the host's namespace`);
    if (utf8Length(payloadJson) > MAX_PAYLOAD_BYTES) return refuse(topic, 'payload too large');
    let payload: unknown;
    try {
      payload = JSON.parse(payloadJson);
    } catch {
      return refuse(topic, 'payload is not JSON');
    }
    const now = Date.now();
    if (now - windowStart >= 1000) {
      windowStart = now;
      windowCount = 0;
    }
    if (++windowCount > MAX_PUBLISHES_PER_SECOND) return refuse(topic, 'over the rate limit');
    if (subscribed.has(topic)) {
      // A fresh envelope per delivery, through JSON as the runtime's emit does.
      const envelope = JSON.stringify({ topic, payload, from: MOCK_SENDER, panel: MOCK_SENDER, self: true });
      setTimeout(() => {
        if (subscribed.has(topic)) window.__atakBridge?.emit(HOST_EVENT_CHANNEL, JSON.parse(envelope));
      }, 0);
    }
    return 'true';
  },
  subscribeHostEvent(topic: string) {
    log('subscribeHostEvent:', topic);
    subscribed.add(topic);
  },
  unsubscribeHostEvent(topic: string) {
    log('unsubscribeHostEvent:', topic);
    subscribed.delete(topic);
  },
};
