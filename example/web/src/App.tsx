// Page navigation: Home and Test, held in state (no router, so the bundle keeps working from the plugin's web/
// folder with relative URLs and Vite `base: './'`).
import { useState } from 'react';
import { Home } from './pages/Home';
import { TestPage } from './pages/TestPage';

const PAGES = { home: 'Home', test: 'Test' } as const;
type Page = keyof typeof PAGES;

export function App() {
  const [page, setPage] = useState<Page>('home');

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
      {page === 'home' ? <Home /> : <TestPage />}
    </main>
  );
}
