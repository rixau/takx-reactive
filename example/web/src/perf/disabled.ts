// `@perf` in a plain build (vite.config.ts): no Perf page, no perf event handlers, no stand-in load. See enabled.ts.
import type { JSX } from 'react';

export const PERF_ENABLED = false;
export const PerfPage: (() => JSX.Element) | null = null;
