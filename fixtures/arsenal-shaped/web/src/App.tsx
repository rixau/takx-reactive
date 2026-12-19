import { useEffect, useState } from 'react';
import {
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
import { Store } from './Store';

type Source = 'startup' | 'event' | 'action';
const message = (e: unknown): string => (e instanceof Error ? e.message : String(e));

const SIGN_IN_DELAY_MS = '300';
const SLOW_MS = 1500;
/** The plugin's icon route (IconRoute.java), relative to index.html: under the session token in TAKX, proxied under dev. */
const ICON_ROUTE = 'x/icon/fixture';
/** The slow request's delay: SLOW_MS, or `data-ms` on #btn-slow (the e2e's 5 s responsiveness check sets it). */
const slowMs = (): number => Number(document.getElementById('btn-slow')?.dataset.ms ?? SLOW_MS);

export function App({ hostReady }: { hostReady: Promise<HostReady> }) {
  const [ready, setReady] = useState<HostReady | 'waiting'>('waiting');
  const [auth, setAuth] = useState<{ state: AuthState; source: Source } | null>(null);
  const [visible, setVisible] = useState<boolean>(panelVisible());
  // fixture-auth events received, and whether the panel was visible (window._takxPanel) when the last one arrived.
  const [authEvents, setAuthEvents] = useState(0);
  const [authVisibleAtEvent, setAuthVisibleAtEvent] = useState('');
  const [ping, setPing] = useState('');
  const [slow, setSlow] = useState('');
  const [iconLoads, setIconLoads] = useState(0);
  const [iconStatus, setIconStatus] = useState('');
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
      on(VISIBLE_EVENT, (data) => {
        setEvents(received.events);
        // No re-read on dropDownVisible: true (#186): an event emitted while the panel was hidden is queued and
        // arrives right after it.
        setVisible(data === true);
      }),
    ];
    // Read the visibility again now that the listener is in place (#361). The first read ran during the first render,
    // and React runs this effect in a later task, sometimes seconds later while TAKX moves the panel at startup: a
    // dropDownVisible sent in between reached no listener, and the page kept the old value. From here on every change
    // arrives as an event, and window._takxPanel always holds the last one sent.
    setVisible(panelVisible());
    let live = true;
    hostReady.then((how) => {
      if (!live) return;
      setReady(how);
      // The bridges (and window._takxPanel) may have arrived after the first render: read it now that they're there.
      if (how !== 'timeout') {
        setVisible(panelVisible());
        readAuth('startup');
      }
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
        <button id="btn-signin" disabled={ready === 'waiting'} onClick={() => {
          // Async (#189): the state arrives as the fixture-auth event (also on show, if the panel is hidden meanwhile);
          // the promise only matters if the call itself fails.
          authBridge()?.signIn(SIGN_IN_DELAY_MS).catch((e) => setAuth({ state: { signedIn: false, user: null, error: message(e) }, source: 'action' }));
        }}>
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
          // Async (#189): the request runs on the plugin's bridge threads; the page stays responsive meanwhile.
          apiBridge()!.request(`/slow?ms=${slowMs()}`).then(
            (json) => {
              const r = parse<{ status: number; body: string; thread: string }>(json);
              setSlow(`${r.status} ${r.body} via ${r.thread}`);
            },
            (e) => setSlow(`error ${message(e)}`),
          );
        }}>
          Slow request
        </button>{' '}
        <span id="slow-result">{slow}</span>
      </section>
      <section>
        <button id="btn-icon" disabled={ready === 'waiting'} onClick={() => {
          // A plugin route (#227, #230): the plugin's Java fetches the icon with the session and serves it on the
          // panel's own origin, so a relative URL is all the page needs. The query only makes each click a new load.
          setIconLoads((n) => n + 1);
          setIconStatus('pending');
        }}>
          Load the icon
        </button>{' '}
        <span id="icon-status">{iconStatus}</span>{' '}
        {iconLoads > 0 && (
          <img key={iconLoads} id="icon" alt="icon" src={`${ICON_ROUTE}?n=${iconLoads}`} width={16} height={16}
            onLoad={() => setIconStatus('loaded')} onError={() => setIconStatus('error')} />
        )}
      </section>
      <Store ready={ready === 'takxready' || ready === 'already-injected'} />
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
