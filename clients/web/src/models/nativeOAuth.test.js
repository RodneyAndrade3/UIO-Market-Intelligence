// @vitest-environment node
import { createClient } from '@supabase/supabase-js';
import { afterEach, expect, it, vi } from 'vitest';
import { createNativeFlow, nativeBridge } from './nativeOAuth.js';
import { createOAuthStorage } from './oauthStorage.js';
import { createAuthModel } from './authModel.js';
import { createOAuthModel } from './oauthModel.js';

const env = { VITE_SUPABASE_URL: 'https://project.example.test', VITE_NATIVE_OAUTH: 'true',
  VITE_NATIVE_AUTH_ORIGIN: 'https://login.example.test' };
const android = 'https://login.example.test/access/android';
const windows = 'http://127.0.0.1:43821/access/windows';
const user = { id: 'synthetic-subject' };
const session = { access_token: 'isolated', expires_at: Math.floor(Date.now() / 1000) + 300, user };
const available = async () => ({ ok: true, json: async () => ({ external: { google: true, azure: true } }) });
const ok = { status: 200, ok: true, json: async () => ({ accountId: 'own', roles: ['STUDY_OWNER'] }) };
afterEach(() => vi.useRealTimers());

function sdk() {
  const memory = new Map();
  const { storage, storageKey } = createOAuthStorage('native', {
    setItem: (key, value) => memory.set(key, value),
    getItem: key => memory.get(key) ?? null,
    removeItem: key => memory.delete(key),
  });
  const transport = vi.fn(async (url, init) => {
    expect(String(url)).toBe(env.VITE_SUPABASE_URL + '/auth/v1/token?grant_type=pkce');
    expect(init.method).toBe('POST');
    return Response.json({ ...session, expires_in: 300, refresh_token: 'synthetic-refresh', token_type: 'bearer' });
  });
  const { auth } = createClient(env.VITE_SUPABASE_URL, 'sb_publishable_test_only', {
    auth: { storage, storageKey, flowType: 'pkce', autoRefreshToken: false, detectSessionInUrl: false },
    global: { fetch: transport },
  });
  return { auth, transport };
}

it.each([[android, 'google'], [android, 'azure'], [windows, 'google'], [windows, 'azure']])(
  'uses the Supabase SDK and a matching PKCE verifier on %s with %s', async (target, provider) => {
    const { auth, transport } = sdk();
    let challenge;
    const invoke = vi.fn(async (...args) => {
      const { url, state } = args.at(-1);
      expect(state).toMatch(/^[0-9a-f]{64}$/);
      const params = new URL(url).searchParams;
      expect(params.get('provider')).toBe(provider);
      expect(params.get('scopes')).toBe(provider === 'azure' ? 'email' : null);
      expect(params.get('redirect_to')).toBe(target + '?state=' + state);
      challenge = params.get('code_challenge');
      return { callbackUrl: target + '?code=one&state=' + state };
    });
    const host = target === android
      ? { location: { origin: 'https://localhost' }, Capacitor: { nativePromise: invoke } }
      : { location: { origin: 'https://tauri.localhost' }, __TAURI__: { core: { invoke } } };
    const flow = createNativeFlow(auth, nativeBridge(env, host));
    const result = await flow.exchange(provider);
    expect(invoke.mock.calls[0].slice(0, -1)).toEqual(target === android ? ['UIOOAuth', 'open'] : ['oauth_open']);
    expect(result.user.id).toBe(user.id);
    expect(transport).toHaveBeenCalledTimes(1);
    const body = JSON.parse(transport.mock.calls[0][1].body);
    expect(body.auth_code).toBe('one');
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(body.code_verifier));
    const encoded = btoa(String.fromCharCode(...new Uint8Array(digest))).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
    expect(challenge).toBe(encoded);
  });

it('keeps native OAuth off until the build and shell match', () => {
  const host = { location: { origin: 'https://localhost' }, Capacitor: { nativePromise() {} } };
  expect(nativeBridge({}, host)).toBeNull();
  expect(nativeBridge(env, { ...host, location: { origin: 'https://other.example.test' } })).toBeNull();
  for (const invalid of ['http://public.example.test', 'https://test.invalid/path', 'https://a:b@test.invalid']) {
    expect(nativeBridge({ ...env, VITE_NATIVE_AUTH_ORIGIN: invalid }, host)).toBeNull();
  }
});

function fixture() {
  const { auth, transport } = sdk();
  const bridge = { issuer: env.VITE_SUPABASE_URL, callback: windows, cancel: vi.fn(),
    open: vi.fn(async ({ state }) => ({ callbackUrl: windows + '?state=' + state + '&code=valid' })) };
  const flow = createNativeFlow(auth, bridge);
  return { auth, bridge, flow, transport };
}

it.each(['origin', 'path', 'state', 'duplicate', 'code', 'error', 'fragment', 'flow-id', 'expired'])(
  'does not redeem an invalid native return (%s)', async reason => {
    const { bridge, flow, transport } = fixture();
    bridge.open.mockImplementationOnce(async ({ state }) => {
      const valid = windows + '?state=' + state + '&code=valid';
      if (reason === 'expired') vi.spyOn(Date, 'now').mockReturnValueOnce(Date.now() + 301_000);
      return { callbackUrl: ({
        origin: valid.replace('127.0.0.1', 'localhost'), path: valid.replace('windows', 'android'),
        state: valid.replace(state, 'stale'), duplicate: valid + '&state=x', code: valid + '&code=again',
        error: valid + '&error=denied', fragment: valid + '#access_token=bad',
        'flow-id': valid + '&sb_flow_id=external', expired: valid,
      })[reason] };
    });
    await expect(flow.exchange('google')).rejects.toThrow();
    vi.restoreAllMocks();
    expect(transport).not.toHaveBeenCalled();
  });

it('rejects duplicate attempts, cancellation and delayed returns without redeeming the code', async () => {
  const { bridge, flow, transport } = fixture();
  let finish;
  bridge.open.mockImplementationOnce(({ state }) => new Promise(resolve => {
    finish = () => resolve({ callbackUrl: windows + '?code=late&state=' + state });
  }));
  const pending = flow.exchange('azure');
  await expect(flow.exchange('azure')).rejects.toThrow();
  await vi.waitFor(() => expect(finish).toBeDefined());
  flow.cancel();
  await expect(pending).rejects.toThrow();
  finish();
  expect(bridge.cancel).toHaveBeenCalledTimes(1);
  expect(transport).not.toHaveBeenCalled();
});

it.each(['google','azure'])('applies the account gate after %s then permits a new attempt after logout', async provider => {
  const { auth, flow } = fixture();
  const request = vi.fn().mockResolvedValueOnce({ status: 401 }).mockResolvedValueOnce({ status: 204 }).mockResolvedValue(ok);
  const model = createAuthModel(auth, request, globalThis, { nativeFlow: flow, googleEnrollment: true, microsoftEnrollment: true,
    accountEndpoint: 'https://api.example.test/api/v1/account' });
  const oauth = createOAuthModel(auth, { nativeLogin: model.signInNative, cancel: flow.cancel }, available, 'https://localhost');
  await model.start(); await oauth.start();
  await oauth.signIn(provider);
  expect(model.getSnapshot().account?.accountId).toBe('own');
  expect(request.mock.calls.map(([url]) => new URL(url).pathname)).toEqual(['/api/v1/account','/api/v1/account/enrollment','/api/v1/account']);
  expect(oauth.getSnapshot().redirecting).toBe(false);
  vi.spyOn(auth, 'signOut').mockResolvedValue({ error: null });
  await model.signOut();
  await oauth.signIn(provider);
  expect(model.getSnapshot().status).toBe('authenticated');
  expect(request).toHaveBeenCalledTimes(4);
  model.stop(); oauth.stop();
});

it('hides Android providers without a verified link and keeps email available', async () => {
  const host = { location: { origin: 'https://localhost' },
    Capacitor: { nativePromise: vi.fn(async () => ({ available: false })) } };
  const oauth = createOAuthModel({}, { nativeAvailable: nativeBridge(env, host).available }, available, 'https://localhost');
  await oauth.start();
  expect(oauth.getSnapshot().providers).toEqual([]);
  expect(host.Capacitor.nativePromise).toHaveBeenCalledWith('UIOOAuth', 'available', {});
  oauth.stop();
});

it('ignores a provider exchange completed after logout', async () => {
  const { auth, flow } = fixture();
  let finish;
  vi.spyOn(auth, 'exchangeCodeForSession').mockImplementation(() => new Promise(resolve => {
    finish = () => resolve({ data: { session } });
  }));
  const request = vi.fn();
  const model = createAuthModel(auth, request, globalThis, { nativeFlow: flow });
  await model.start();
  vi.spyOn(auth, 'signOut').mockResolvedValue({ error: null });
  const pending = model.signInNative('google');
  await vi.waitFor(() => expect(finish).toBeDefined());
  await model.signOut(); finish(); await pending;
  expect(request).not.toHaveBeenCalled();
  expect(model.getSnapshot().status).toBe('anonymous');
  model.stop();
});
