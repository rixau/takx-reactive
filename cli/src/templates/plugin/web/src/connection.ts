import { useEffect, useState } from 'react';
import { getVersionInfo, type VersionInfo } from '@takx-reactive/sdk';

export interface Connection {
  info: VersionInfo;
  /** `takxready` events this page has received; the runtime dispatches one after each injection of window._takx. */
  readyEvents: number;
  /** Version problems to show; empty when everything is compatible. */
  problems: string[];
}

const comparable = (v: string) => v !== 'unknown' && v !== 'mock';
const line = (v: string) => v.split('.').slice(0, 2).join('.');

/**
 * Version problems: the SDK's own SDK/bridge check (`mismatch`), and the runtime's rule that the bridge must be on
 * the runtime's major.minor. The runtime refuses such a page before it loads, so the second rarely shows.
 */
export function versionProblems(info: VersionInfo): string[] {
  const problems: string[] = [];
  if (info.mismatch) problems.push(info.mismatch);
  if (info.native && comparable(info.bridge) && comparable(info.runtime) && line(info.bridge) !== line(info.runtime)) {
    problems.push(
      `Bridge ${info.bridge} is not on the runtime's ${line(info.runtime)}.x line (runtime ${info.runtime}). ` +
        'Rebuild the plugin against the installed runtime.',
    );
  }
  return problems;
}

/** The bridge connection and every version, re-read on each `takxready`. */
export function useConnection(): Connection {
  const read = () => ({ info: getVersionInfo(), readyEvents: window.__takxreadyCount ?? 0 });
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
