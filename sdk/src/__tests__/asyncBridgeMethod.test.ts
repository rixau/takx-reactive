import { describe, expect, it } from 'vitest';
import type { AsyncBridgeMethod } from '../index';

// #189: the type a page gives a custom bridge's async method. The runtime makes the function; here a stand-in.
describe('AsyncBridgeMethod', () => {
  it('types a function that returns a Promise of the result', async () => {
    const list: AsyncBridgeMethod<[query: string]> = (q) => Promise.resolve(JSON.stringify([q]));
    const install: AsyncBridgeMethod<[id: string], void> = () => Promise.resolve();
    const count: AsyncBridgeMethod<[], number> = () => Promise.resolve(3);
    expect(JSON.parse(await list('maps'))).toEqual(['maps']);
    await expect(install('x')).resolves.toBeUndefined();
    await expect(count()).resolves.toBe(3);
    // @ts-expect-error: the arguments are typed
    void list(1);
  });
});
