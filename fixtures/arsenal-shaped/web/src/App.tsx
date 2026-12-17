import { useEffect, useState } from 'react';
import {
  API_EVENT,
  AUTH_EVENT,
  VISIBLE_EVENT,
  apiBridge,
  authBridge,
  missingBridgeMethods,
  on,
  eventGlobal,
  inTakxAtStartup,
  panelVisible,
  parse,
  received,
  type AuthState,
  type HostReady,
} from './host';

type Source = 'startup' | 'event' | 'action';
interface ApiEvent {
  id: string;
  kind: 'response' | 'image' | 'error';
  status?: number;
  body?: string;
  dataUri?: string | null;
  error?: string;
  thread?: string;
}

const SIGN_IN_DELAY_MS = '300';
const SLOW_MS = 1500;

export function App({ hostReady }: { hostReady: Promise<HostReady> }) {
  const [ready, setReady] = useState<HostReady | 'waiting'>('waiting');
  const [auth, setAuth] = useState<{ state: AuthState; source: Source } | null>(null);
  const [visible, setVisible] = useState<boolean>(panelVisible());
  // fixture-auth events received, and whether the panel was visible (window._takxPanel) when the last one arrived.
  const [authEvents, setAuthEvents] = useState(0);
  const [authVisibleAtEvent, setAuthVisibleAtEvent] = useState('');
  const [ping, setPing] = useState('');
  const [slow, setSlow] = useState('');
  const [icon, setIcon] = useState<{ src: string | null; status: string }>({ src: null, status: '' });
  const [events, setEvents] = useState(0);

  const readAuth = (source: Source) => {
    const b = authBridge();
    if (b) setAuth({ state: parse<AuthState>(b.getAuthState()), source });
  };

  useEffect(() => {
    const offs = [
      on(AUTH_EVENT, (data) => {
        setEvents(received.events);
        setAuthEvents((n) => n + 1);
        setAuthVisibleAtEvent(String(panelVisible()));
        if (data && typeof data === 'object') setAuth({ state: data as AuthState, source: 'event' });
      }),
      on(API_EVENT, (data) => {
        setEvents(received.events);
        const e = data as ApiEvent;
        if (e.id === 'slow') setSlow(e.kind === 'response' ? `${e.status} ${e.body} via ${e.thread}` : `error ${e.error}`);
        if (e.id === 'icon') setIcon({ src: e.dataUri ?? null, status: e.kind === 'image' ? `${e.status}` : `error ${e.error}` });
      }),
      on(VISIBLE_EVENT, (data) => {
        setEvents(received.events);
        // No re-read on dropDownVisible: true (#186): an event emitted while the panel was hidden is queued and
        // arrives right after it.
        setVisible(data === true);
      }),
    ];
    let live = true;
    hostReady.then((how) => {
      if (!live) return;
      setReady(how);
      if (how !== 'timeout') readAuth('startup');
    });
    return () => {
      live = false;
      offs.forEach((off) => off());
    };
  }, []);

  const missing = ready === 'waiting' || ready === 'timeout' ? [] : missingBridgeMethods();
  return (
    <main style={{ fontFamily: 'sans-serif', padding: 12 }}>
      <h1>Arsenal-shaped fixture</h1>
      <section>
        <p>
          Session:{' '}
          <span id="auth-status" data-source={auth?.source ?? ''}>
            {auth === null ? 'unknown' : auth.state.signedIn ? `signed in as ${auth.state.user}` : auth.state.error ? `error: ${auth.state.error}` : 'signed out'}
          </span>
        </p>
        <button id="btn-signin" disabled={ready === 'waiting'} onClick={() => authBridge()?.signIn(SIGN_IN_DELAY_MS)}>
          Sign in
        </button>{' '}
        <button id="btn-signout" disabled={ready === 'waiting'} onClick={() => {
          const b = authBridge();
          if (b) setAuth({ state: parse<AuthState>(b.signOut()), source: 'action' });
        }}>
          Sign out
        </button>
      </section>
      <section>
        <button id="btn-ping" disabled={ready === 'waiting'} onClick={() => {
          const r = parse<{ status?: number; body?: string; error?: string }>(apiBridge()!.get('/ping'));
          setPing(r.error ? `error ${r.error}` : `${r.status} ${r.body}`);
        }}>
          Ping the API
        </button>{' '}
        <span id="ping-result">{ping}</span>
      </section>
      <section>
        <button id="btn-slow" disabled={ready === 'waiting'} onClick={() => {
          setSlow('pending');
          apiBridge()!.request('slow', `/slow?ms=${SLOW_MS}`);
        }}>
          Slow request
        </button>{' '}
        <span id="slow-result">{slow}</span>
      </section>
      <section>
        <button id="btn-icon" disabled={ready === 'waiting'} onClick={() => {
          setIcon({ src: null, status: 'pending' });
          apiBridge()!.fetchImage('icon', '/icon.png');
        }}>
          Load the icon
        </button>{' '}
        <span id="icon-status">{icon.status}</span> {icon.src && <img id="icon" alt="icon" src={icon.src} width={16} height={16} />}
      </section>
      <footer style={{ marginTop: 16, fontSize: 12, color: '#666' }}>
        <div>host: <span id="diag-ready">{ready}</span></div>
        <div>in TAKX at startup (user agent): <span id="diag-in-takx">{String(inTakxAtStartup)}</span></div>
        <div>window.__atakBridge: <span id="diag-channel">{eventGlobal()}</span></div>
        <div>bridges: <span id="diag-bridges">{ready === 'waiting' ? '' : missing.length === 0 ? 'all' : `missing ${missing.join(', ')}`}</span></div>
        <div>visible: <span id="diag-visible">{String(visible)}</span>, auth events: <span id="diag-auth-events">{authEvents}</span> (visible at the last: <span id="diag-auth-visible">{authVisibleAtEvent}</span>), events: <span id="diag-events">{events}</span></div>
      </footer>
    </main>
  );
}
