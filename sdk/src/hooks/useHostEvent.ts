// Host event bus hooks (#30), the TAKX counterparts of atak-reactive's `useIntent` and `useIntentCallback`.
// Rule (docs/decisions/25-missing-bridge-methods.md): never throw from render, effects or subscriptions.
// subscribeHostEvent never throws a bridge error and re-subscribes on takxready itself; an invalid topic (or one
// over the 256-topic cap) is logged here instead of thrown, so it can't unmount the panel. docs/decisions/30-host-event-bus.md.
import { useEffect, useRef, useState } from 'react';
import type { HostEvent, HostEventListener } from '../types/hostEvents';
import { subscribeHostEvent } from '../bridge/hostEvents';

function subscribeOrLog<T>(topic: string, fn: HostEventListener<T>): () => void {
  try {
    return subscribeHostEvent(topic, fn);
  } catch (e) {
    console.error(e instanceof Error ? e.message : e);
    return () => {};
  }
}

/**
 * The last event published on `topic`, or `null` until one arrives (and again after `topic` changes).
 * Subscribes on mount, unsubscribes on unmount. TAKX-only; replaces `useIntent(action)`.
 */
export function useHostEvent<T = unknown>(topic: string): HostEvent<T> | null {
  const [last, setLast] = useState<{ topic: string; event: HostEvent<T> } | null>(null);
  useEffect(() => subscribeOrLog<T>(topic, (event) => setLast({ topic, event })), [topic]);
  return last && last.topic === topic ? last.event : null;
}

/**
 * Calls `callback` with each event published on `topic` while mounted. The latest `callback` is always the one
 * called, so it can read current props and state; changing it doesn't re-subscribe.
 * TAKX-only; replaces `useIntentCallback(action, callback)`.
 */
export function useHostEventCallback<T = unknown>(topic: string, callback: HostEventListener<T>): void {
  const ref = useRef(callback);
  useEffect(() => {
    ref.current = callback;
  });
  useEffect(() => subscribeOrLog<T>(topic, (event) => ref.current(event)), [topic]);
}
