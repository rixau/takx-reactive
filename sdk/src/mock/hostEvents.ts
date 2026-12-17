import type { HostEventsBridge } from '../types';
import {
  HOST_EVENT_CHANNEL,
  HOST_NAMESPACE,
  MAX_PAYLOAD_BYTES,
  MAX_PAYLOAD_BYTES_PER_SECOND,
  MAX_PUBLISHES_PER_SECOND,
  checkTopic,
  deliveredBytes,
  namespaceOf,
  utf8Length,
} from '../bridge/hostEventRules';
import { log } from './util';
import { dispatchChannelEvent } from '../events';

/** The plugin id and panel name the mock stamps on events (outside TAKX the page has no plugin id). */
export const MOCK_SENDER = 'mock';

const subscribed = new Set<string>();
let windowStart = 0;
let windowCount = 0;
let windowBytes = 0;

function refuse(topic: string, reason: string): string {
  log(`publishHostEvent ${topic} refused: ${reason}`);
  return `refused:${reason}`;
}

/**
 * Loops published events back to this page, as the runtime does for a single panel: only topics the page has
 * subscribed to, delivered on a later task (never inside `publishHostEvent`), with the runtime's checks and refusal
 * reasons (topic, `takx/` namespace, one complete JSON value, size, count and byte rate). It can't check namespace ownership: outside TAKX there's no plugin id,
 * so every namespace counts as the page's own. #30.
 */
export const hostEventsMock: HostEventsBridge = {
  publishHostEvent(topic: string, payloadJson: string) {
    log('publishHostEvent:', topic, payloadJson);
    try {
      checkTopic(topic);
    } catch {
      return refuse(topic, 'topic');
    }
    if (namespaceOf(topic) === HOST_NAMESPACE) return refuse(topic, 'reserved');
    if (utf8Length(payloadJson) > MAX_PAYLOAD_BYTES) return refuse(topic, 'size');
    let payload: unknown;
    try {
      payload = JSON.parse(payloadJson);
    } catch {
      return refuse(topic, 'payload'); // JSON.parse, like the runtime's strict parser, takes one whole value only
    }
    // As the runtime: size again, and the byte budget, on the canonical script-safe text that is delivered.
    const bytes = deliveredBytes(payloadJson);
    if (bytes > MAX_PAYLOAD_BYTES) return refuse(topic, 'size');
    const now = Date.now();
    if (now - windowStart >= 1000) {
      windowStart = now;
      windowCount = 0;
      windowBytes = 0;
    }
    if (windowCount + 1 > MAX_PUBLISHES_PER_SECOND) return refuse(topic, 'rate');
    if (windowBytes + bytes > MAX_PAYLOAD_BYTES_PER_SECOND) return refuse(topic, 'bytes');
    windowCount++;
    windowBytes += bytes;
    if (subscribed.has(topic)) {
      // As the runtime builds it: the re-serialised payload first, the stamped fields after it, through JSON.
      const envelope = JSON.stringify({ payload, topic, from: MOCK_SENDER, panel: MOCK_SENDER, self: true });
      setTimeout(() => {
        if (subscribed.has(topic)) dispatchChannelEvent(HOST_EVENT_CHANNEL, JSON.parse(envelope));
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
