// TAKX's theme tokens (#52): getTheme/useTheme read what the runtime set on :root.
import { describe, it, expect, afterEach } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { THEME_TOKENS, getTheme, useTheme } from '../theme';
import * as sdk from '../index';

const root = () => document.documentElement;

/** What the runtime's script does (ThemeTokens.Snapshot.script). */
function runtimeSets(tokens: Record<string, string>, dark: boolean) {
  for (const [k, v] of Object.entries(tokens)) root().style.setProperty(k, v);
  root().classList.toggle('takx-dark', dark);
  root().classList.toggle('takx-light', !dark);
  window.dispatchEvent(new Event('takxthemechange'));
}

afterEach(() => {
  for (const name of THEME_TOKENS) root().style.removeProperty(name);
  root().classList.remove('takx-dark', 'takx-light');
});

describe('getTheme', () => {
  it('is empty outside TAKX', () => {
    expect(getTheme()).toEqual({ dark: null, tokens: {} });
  });

  it('reads every token and dark/light from the document', () => {
    runtimeSets({ '--takx-color-background': '#252526', '--takx-font-family': '"Noto Sans", sans-serif' }, true);
    expect(getTheme()).toEqual({
      dark: true,
      tokens: { '--takx-color-background': '#252526', '--takx-font-family': '"Noto Sans", sans-serif' },
    });
    runtimeSets({}, false);
    expect(getTheme().dark).toBe(false);
  });
});

describe('useTheme', () => {
  it('follows takxthemechange and keeps the same object when nothing changed', () => {
    const { result } = renderHook(() => useTheme());
    expect(result.current.dark).toBeNull();
    act(() => runtimeSets({ '--takx-color-accent': '#dad4bc' }, true));
    expect(result.current).toEqual({ dark: true, tokens: { '--takx-color-accent': '#dad4bc' } });
    const before = result.current;
    act(() => window.dispatchEvent(new Event('takxthemechange')));
    expect(result.current).toBe(before);
    act(() => runtimeSets({ '--takx-color-accent': '#ff0000' }, false));
    expect(result.current).toEqual({ dark: false, tokens: { '--takx-color-accent': '#ff0000' } });
  });

  it('picks up a theme set between render and its effect, and on takxready', () => {
    runtimeSets({ '--takx-color-background': '#000000' }, true);
    const { result } = renderHook(() => useTheme());
    expect(result.current.tokens['--takx-color-background']).toBe('#000000');
    act(() => {
      root().style.setProperty('--takx-color-background', '#111111');
      window.dispatchEvent(new Event('takxready'));
    });
    expect(result.current.tokens['--takx-color-background']).toBe('#111111');
  });
});

it('is exported from the package root', () => {
  expect(typeof sdk.useTheme).toBe('function');
  expect(typeof sdk.getTheme).toBe('function');
  expect(sdk.THEME_TOKENS).toBe(THEME_TOKENS);
  expect(sdk.THEME_CHANGE_EVENT).toBe('takxthemechange');
});
