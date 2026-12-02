// The demo pages (#137) in jsdom: with the SDK's mock bridge (a browser outside TAKX), inside TAKX before takxready,
// and on a bridge that lacks a method. What they do in TAKX itself is checked by the `demo` check set
// (src/checks/demo.ts), against TakxTruth.
import { afterEach, describe, expect, it } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { THEME_TOKENS } from '@takx-reactive/sdk';
import { App } from '../../src/App';
import { EventsPage, INBOX } from '../../src/pages/EventsPage';
import { MapPage } from '../../src/pages/MapPage';
import { SettingsPage, SETTINGS } from '../../src/pages/SettingsPage';

const realUserAgent = navigator.userAgent;
function userAgent(ua: string) {
  Object.defineProperty(window.navigator, 'userAgent', { value: ua, configurable: true });
}

afterEach(() => {
  cleanup();
  delete window._takx;
  userAgent(realUserAgent);
  for (const k of Object.values(SETTINGS)) localStorage.removeItem(`mock_pref_${k}`);
  for (const t of THEME_TOKENS) document.documentElement.style.removeProperty(t);
});

const $ = (selector: string) => document.querySelector<HTMLElement>(selector);

describe('App', () => {
  it('has Home, Map, Settings, Events and Test, in that order', () => {
    render(<App />);
    expect([...document.querySelectorAll('nav button')].map((b) => b.textContent)).toEqual(['Home', 'Map', 'Settings', 'Events', 'Test']);
    fireEvent.click($('#nav-map')!);
    expect($('#map-name')).not.toBeNull();
  });
});

describe('outside TAKX (mock bridge)', () => {
  it('Map drops markers and a circle and removes all without an error', () => {
    render(<MapPage />);
    fireEvent.change($('#map-name')!, { target: { value: 'Here' } });
    for (const id of ['#map-drop-self', '#map-add-circle', '#map-remove-all', '#map-group-visible', '#map-group-create']) {
      fireEvent.click($(id)!);
      expect($('#map-error'), id).toBeNull();
    }
    // No marker of this page is hidden in TAKX (the mock has no map), so the button still offers Hide.
    expect(screen.getByText('Hide mine in Friendly')).toBeTruthy();
    expect($('#map-group-create')!.textContent).toBe('Remove group "takx-reactive example"');
    expect($('#map-group-note')!.textContent).toContain('stays empty');
    // The page's own group survives a page change.
    cleanup();
    render(<MapPage />);
    expect($('#map-group-create')!.textContent).toBe('Remove group "takx-reactive example"');
    fireEvent.click($('#map-group-create')!);
    expect($('#map-group-create')!.textContent).toBe('Create group "takx-reactive example"');
  });

  it('Settings writes a string, a number and a boolean and shows what is stored', async () => {
    render(<SettingsPage />);
    fireEvent.change($('#settings-callsign')!, { target: { value: 'ALPHA' } });
    fireEvent.change($('#settings-radius')!, { target: { value: '42.5' } });
    fireEvent.click($('#settings-save')!);
    fireEvent.click($('#settings-grid')!);
    await waitFor(() => expect($('[data-stored="callsign"]')!.textContent).toBe('"ALPHA"'));
    expect($('[data-stored="radius"]')!.textContent).toBe('42.5');
    expect($('[data-stored="grid"]')!.textContent).toBe('true');
    expect(localStorage.getItem(`mock_pref_${SETTINGS.radius}`)).toBe('42.5');
  });

  it('Events publishes on the inbox and lists the message it gets back', async () => {
    render(<EventsPage />);
    expect(INBOX).toBe('takx-reactive-example/inbox/demo');
    fireEvent.change($('#events-text')!, { target: { value: 'ping-1' } });
    fireEvent.click($('#events-publish')!);
    await waitFor(() => expect($('[data-received="ping-1"]')!.textContent).toContain('(this page)'));
  });

  it('Events shows every theme token and follows takxthemechange', () => {
    render(<EventsPage />);
    expect(document.querySelectorAll('[data-token]').length).toBe(THEME_TOKENS.length);
    expect($('[data-token="--takx-color-accent"]')!.dataset.value).toBe('');
    act(() => {
      document.documentElement.style.setProperty('--takx-color-accent', '#dad4bc');
      window.dispatchEvent(new Event('takxthemechange'));
    });
    expect($('[data-token="--takx-color-accent"]')!.dataset.value).toBe('#dad4bc');
  });
});

describe('inside TAKX', () => {
  it('before takxready every page says it is waiting instead of crashing', () => {
    userAgent(`${realUserAgent} TakxReactive/0.1.0`);
    for (const [Page, id] of [[MapPage, '#map-blocked'], [SettingsPage, '#settings-blocked'], [EventsPage, '#events-blocked']] as const) {
      render(<Page />);
      expect($(id)!.textContent).toContain('Waiting for TAKX');
      cleanup();
    }
  });

  it('a bridge without a method gets a message naming it', () => {
    userAgent(`${realUserAgent} TakxReactive/0.1.0`);
    window._takx = { getBridgeVersion: () => 'mock', subscribe() {}, unsubscribe() {} } as unknown as typeof window._takx;
    render(<MapPage />);
    expect($('#map-blocked')!.textContent).toContain('has no addMarker');
  });
});
