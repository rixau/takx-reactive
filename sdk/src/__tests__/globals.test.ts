import { readdirSync, readFileSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { describe, it, expect } from 'vitest';

/** #1 Phase 2: the bridge global is `window._takx`. atak-reactive's `window._atak` must not be read anywhere. */
describe('bridge global', () => {
  it('no SDK source references _atak', () => {
    const src = join(__dirname, '..');
    const files: string[] = [];
    const walk = (dir: string) => {
      for (const name of readdirSync(dir)) {
        const path = join(dir, name);
        if (statSync(path).isDirectory()) {
          if (name !== '__tests__') walk(path);
        } else if (/\.tsx?$/.test(name)) files.push(path);
      }
    };
    walk(src);
    expect(files.length).toBeGreaterThan(10);
    // `_atak` as a whole identifier; `__atakBridge` (the event global, 9-event-global-name.md) is allowed.
    const offenders = files.filter((f) => /(^|[^_\w])_atak\b/.test(readFileSync(f, 'utf-8')));
    expect(offenders).toEqual([]);
  });
});
