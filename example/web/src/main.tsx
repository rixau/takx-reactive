import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import './runtimeProbe';
import './checks/runner';
import './checks/phase1';
import './checks/testPage';
import './perf/scenario';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
