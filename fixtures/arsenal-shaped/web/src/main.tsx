import { createRoot } from 'react-dom/client';
import { installEventChannel, whenHostReady } from './host';
import { App } from './App';

// Before anything else: the runtime's first event can come before React has rendered (#146), and the bridges may
// arrive (takxready) before React's first effect runs.
installEventChannel();
const hostReady = whenHostReady();
createRoot(document.getElementById('root')!).render(<App hostReady={hostReady} />);
