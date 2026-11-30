// The Perf harness in the bundle (#103): what `@perf` resolves to in a perf build (VITE_PERF=true, from
// `./gradlew :example:jar -PexamplePerf=true`) and on the dev server. A plain build resolves `@perf` to disabled.ts,
// so the published example carries none of it (vite.config.ts).
import type { JSX } from 'react';
import './scenario';
import { PerfPage as Page } from '../pages/PerfPage';

export const PERF_ENABLED = true;
export const PerfPage: (() => JSX.Element) | null = Page;
