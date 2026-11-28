import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { Home } from './pages/Home';
import './runtimeProbe';
import './checks/runner';
import './checks/phase1';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <main style={{ padding: 12 }}>
      <header style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', marginBottom: 12 }}>
        <h1 style={{ fontSize: 16, margin: 0 }}>takx-reactive example</h1>
        <span style={{ fontSize: 12, color: '#8d99ae' }}>Home</span>
      </header>
      <Home />
    </main>
  </StrictMode>,
);
