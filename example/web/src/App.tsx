// Page navigation: Home and Test, plus Perf in a perf build (#103, `@perf`), held in state (no router, so the bundle
// keeps working from the plugin's web/ folder with relative URLs and Vite `base: './'`).
import { useEffect, useState } from 'react';
import { off, on } from '@takx-reactive/sdk';
import { PERF_ENABLED, PerfPage } from '@perf';
import { Home } from './pages/Home';
import { TestPage } from './pages/TestPage';

const ALL_PAGES = { home: 'Home', test: 'Test', perf: 'Perf' } as const;
type Page = keyof typeof ALL_PAGES;
const PAGES: Partial<Record<Page, string>> = PERF_ENABLED ? ALL_PAGES : { home: 'Home', test: 'Test' };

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

  return (
    <main style={{ padding: 12 }}>
      <header style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 12 }}>
        <h1 style={{ fontSize: 16, margin: 0 }}>takx-reactive example</h1>
        <nav style={{ display: 'flex', gap: 8 }}>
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
      {page === 'home' ? <Home /> : page === 'test' ? <TestPage /> : PerfPage ? <PerfPage /> : <Home />}
    </main>
  );
}
