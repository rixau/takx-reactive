import { createRoot } from 'react-dom/client';
import { whenHostReady } from './host';
import { App } from './App';

// Before React renders: the bridges may arrive (takxready) before React's first effect runs. Events need nothing
// here: the runtime's channel (#185) works for any listener, whenever it is added.
const hostReady = whenHostReady();
createRoot(document.getElementById('root')!).render(<App hostReady={hostReady} />);
