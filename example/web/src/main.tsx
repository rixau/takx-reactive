import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import './runtimeProbe';
import './checks/runner';
import './checks/phase1';
import './checks/testPage';
import './checks/demo';

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
