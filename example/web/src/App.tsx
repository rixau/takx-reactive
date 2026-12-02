// Page navigation: Home, Map, Settings, Events and Test (#137), plus Perf in a perf build (#103, `@perf`), held in
// state (no router, so the bundle keeps working from the plugin's web/ folder with relative URLs and Vite `base: './'`).
import { useEffect, useState } from 'react';
import { off, on } from '@takx-reactive/sdk';
import { PERF_ENABLED, PerfPage } from '@perf';
import { EventsPage } from './pages/EventsPage';
import { Home } from './pages/Home';
import { MapPage } from './pages/MapPage';
import { SettingsPage } from './pages/SettingsPage';
import { TestPage } from './pages/TestPage';

const DEMO_PAGES = { home: 'Home', map: 'Map', settings: 'Settings', events: 'Events', test: 'Test' } as const;
type Page = keyof typeof DEMO_PAGES | 'perf';
const PAGES: Partial<Record<Page, string>> = PERF_ENABLED ? { ...DEMO_PAGES, perf: 'Perf' } : DEMO_PAGES;
const VIEWS = { home: Home, map: MapPage, settings: SettingsPage, events: EventsPage, test: TestPage, perf: PerfPage ?? Home };

export function App() {
  const [page, setPage] = useState<Page>('home');
  // The Perf harness (PerfChecks.java) asks for the Perf page before it drives it.
  useEffect(() => {
    if (!PERF_ENABLED) return;
    const show = () => setPage('perf');
    const events = ['perf-show', 'perf-run', 'perf-compare'];
    for (const e of events) on(e, show);
    return () => {
      for (const e of events) off(e, show);
    };
  }, []);

  const View = VIEWS[page];
  return (
    <main style={{ padding: 12 }}>
      <header style={{ display: 'flex', flexWrap: 'wrap', gap: 8, justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 12 }}>
        <h1 style={{ fontSize: 16, margin: 0 }}>takx-reactive example</h1>
        <nav style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
          {(Object.keys(PAGES) as Page[]).map((p) => (
            <button
              key={p}
              type="button"
              id={`nav-${p}`}
              onClick={() => setPage(p)}
              aria-current={page === p ? 'page' : undefined}
              style={{
                fontSize: 12,
                background: 'none',
                border: 'none',
                padding: 0,
                cursor: 'pointer',
                color: page === p ? 'var(--takx-color-accent, #edf2f4)' : 'var(--takx-color-foreground-muted, #8d99ae)',
                textDecoration: page === p ? 'underline' : 'none',
              }}
            >
              {PAGES[p]}
            </button>
          ))}
        </nav>
      </header>
      <View />
    </main>
  );
}
