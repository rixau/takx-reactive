/// <reference types="vite/client" />
// Headless self-check (takx-reactive init --self-check), for takx-reactive's own CI and TAKX sessions. Delete this file
// and its imports in main.tsx and App.tsx before shipping. It reports to window.takxReactiveSelfCheck, which the plugin
// adds only while a session runs (TAKX_REACTIVE_RESULTS_DIR set), so it does nothing otherwise.
import { getVersionInfo } from '@takx-reactive/sdk';
import { useEffect, useState } from 'react';

interface SelfCheckBridge {
  pageReady(
    href: string,
    sdk: string,
    bridge: string,
    runtime: string,
    nativeBridge: string,
    mismatch: string,
    readyEvents: string,
  ): void;
  devStatus(loadId: string, mountId: string, heading: string, hmr: string): void;
}

interface HmrPollStats {
  opened: number;
  connected: number;
  updates: number;
  messages: number;
}

/** This page load: a full reload (instead of a hot update) gets a new one. */
const loadId = Math.random().toString(36).slice(2, 10);
let mountId = '';

function handle(): SelfCheckBridge | undefined {
  return (window as unknown as { takxReactiveSelfCheck?: SelfCheckBridge }).takxReactiveSelfCheck;
}

function report(): void {
  const h = handle();
  if (!h) return;
  const v = getVersionInfo();
  h.pageReady(location.href, v.sdk, v.bridge, v.runtime, String(v.native), v.mismatch ?? '', String(window.__takxreadyCount ?? 0));
  reportDev();
}

/**
 * For `takx-reactive dev` (--checks dev-hmr): the page load, the App's React state (a value
 * kept in useState, which a hot update keeps and a remount or reload doesn't), the heading
 * the page shows now, and the long-poll HMR channel's counts (`window.__takxHmrPoll`, kept by
 * the CLI's HMR shim; absent outside dev).
 */
function reportDev(): void {
  const h = handle();
  if (!h || !mountId) return;
  const stats = (window as unknown as { __takxHmrPoll?: HmrPollStats }).__takxHmrPoll;
  h.devStatus(loadId, mountId, document.querySelector('h1')?.textContent ?? '', stats ? JSON.stringify(stats) : '');
}

/** Called by App on every render: React state that survives a hot update of App.tsx. */
export function useSelfCheckMount(): void {
  const [id] = useState(() => Math.random().toString(36).slice(2, 10));
  useEffect(() => {
    mountId = id;
    reportDev();
  });
}

window.addEventListener('takxready', report);
// The bundle can start after the first takxready (public/takxready-counter.js counted it).
if ((window.__takxreadyCount ?? 0) > 0) report();
// After a hot update the DOM shows the new module; report again (App's effect does too).
import.meta.hot?.on('vite:afterUpdate', () => setTimeout(reportDev, 0));
