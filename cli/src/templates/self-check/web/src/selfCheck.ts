// Headless self-check (takx-reactive init --self-check), for takx-reactive's own CI and TAKX sessions. Delete this file
// and its import in main.tsx before shipping. It reports to window.takxReactiveSelfCheck, which the plugin adds only
// while a session runs (TAKX_REACTIVE_RESULTS_DIR set), so it does nothing otherwise.
import { getVersionInfo } from '@takx-reactive/sdk';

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
}

function report(): void {
  const handle = (window as unknown as { takxReactiveSelfCheck?: SelfCheckBridge }).takxReactiveSelfCheck;
  if (!handle) return;
  const v = getVersionInfo();
  handle.pageReady(location.href, v.sdk, v.bridge, v.runtime, String(v.native), v.mismatch ?? '', String(window.__takxreadyCount ?? 0));
}

window.addEventListener('takxready', report);
// The bundle can start after the first takxready (public/takxready-counter.js counted it).
if ((window.__takxreadyCount ?? 0) > 0) report();
