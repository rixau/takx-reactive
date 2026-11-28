import { useEffect, useState } from 'react';
import { getVersionInfo, type VersionInfo } from '@takx-reactive/sdk';

export interface Connection {
  info: VersionInfo;
  /** `takxready` events this page has received (the runtime dispatches one after every injection), counted from the
   * page's start by public/takxready-counter.js, since the bundle can start after the first one. */
  readyEvents: number;
  /** Version problems to show; empty when everything is compatible. */
  problems: string[];
}

const comparable = (v: string) => v !== 'unknown' && v !== 'mock';
const line = (v: string) => v.split('.').slice(0, 2).join('.');

/**
 * What the page should show about versions. The SDK's own SDK/bridge check (`mismatch`), plus the runtime's rule
 * (docs/decisions/9-runtime-compatibility-rule.md: the bridge must be on the runtime's major.minor). The runtime
 * refuses such a page before it loads, so the second one only shows if that check was bypassed.
 */
export function versionProblems(info: VersionInfo): string[] {
  const problems: string[] = [];
  if (info.mismatch) problems.push(info.mismatch);
  if (info.native && comparable(info.bridge) && comparable(info.runtime) && line(info.bridge) !== line(info.runtime)) {
    problems.push(
      `[takx-reactive] Version mismatch: bridge ${info.bridge} is not on the runtime's ${line(info.runtime)}.x line ` +
        `(runtime ${info.runtime}). Rebuild the plugin against the installed runtime.`,
    );
  }
  return problems;
}

/** The bridge connection and every version, re-read on each `takxready`. */
export function useConnection(): Connection {
  const read = () => ({ info: getVersionInfo(), readyEvents: window.__exampleTakxreadyCount ?? 0 });
  const [state, setState] = useState(read);

  useEffect(() => {
    const onReady = () => setState(read());
    window.addEventListener('takxready', onReady);
    // Injected between the first render and this effect: nothing would re-read it otherwise.
    onReady();
    return () => window.removeEventListener('takxready', onReady);
  }, []);

  return { ...state, problems: versionProblems(state.info) };
}
