import { it, expect, vi } from 'vitest';
import { createOAuthModel, initializeOAuth, readOAuthCallback, oauthMessage } from './oauthModel.js';

const settings = { url: 'https://project.example.test', key: 'sb_publishable_test_only' };
const available = async () => ({ ok: true, json: async () => ({ external: { google: true, azure: true, facebook: true } }) });

it('scrubs the authorization code and preserves the SDK flow identifier without accepting redirect targets', () => {
  const history = { replaceState: vi.fn() };
  const result = readOAuthCallback({ href: 'http://localhost/access/callback?code=isolated-code-test-only&sb_flow_id=test-flow-id&next=https://foreign.example.test' }, history);
  expect(result).toEqual({ code: 'isolated-code-test-only', flowId: 'test-flow-id' });
  expect(history.replaceState).toHaveBeenCalledExactlyOnceWith(null, '', '/');
  expect(readOAuthCallback({ href: 'http://localhost/?code=isolated-test-only' }, history)).toEqual({ code: 'isolated-test-only', flowId: null });
  expect(readOAuthCallback({ href: 'http://localhost/' }, history)).toBeNull();
});

it.each([
  '/access/callback?error=access_denied&error_description=private-detail',
  '/access/callback?code=one&code=two', '/access/callback',
  '/access/callback?code=one&sb_flow_id=first&sb_flow_id=second',
  '/access/callback?code=one#access_token=isolated-test-only', '/foreign-path?code=isolated-test-only',
])('rejects invalid callback %s without exposing provider details', path => {
  const history = { replaceState: vi.fn() };
  expect(readOAuthCallback({ href: 'http://localhost' + path }, history)).toEqual({ error: true });
  expect(history.replaceState).toHaveBeenCalledExactlyOnceWith(null, '', '/');
});

it('delegates code exchange to Supabase and retains only success', async () => {
  const auth = { exchangeCodeForSession: vi.fn(async () => ({ data: { session: { access_token: 'isolated-test-only' } }, error: null })) };
  const initialized = initializeOAuth(auth, { code: 'isolated-code-test-only', flowId: 'test-flow-id' });
  expect(await initialized).toBe(true);
  expect(auth.exchangeCodeForSession).toHaveBeenCalledExactlyOnceWith('isolated-code-test-only', { flowId: 'test-flow-id' });
  expect(await initializeOAuth(auth, { error: true })).toBe(false);
  auth.exchangeCodeForSession.mockRejectedValue(new Error('private-provider-detail'));
  expect(await initializeOAuth(auth, { code: 'isolated-test-only' })).toBe(false);
});

it('discovers only enabled Google and Microsoft providers once across StrictMode', async () => {
  const request = vi.fn(available);
  const model = createOAuthModel({}, settings, request, 'http://localhost:3000');
  const first = model.start(); model.stop(); const second = model.start(); await Promise.all([first, second]);
  expect(request).toHaveBeenCalledTimes(1);
  expect(request).toHaveBeenCalledWith('https://project.example.test/auth/v1/settings', { headers: { apikey: settings.key }, cache: 'no-store' });
  expect(model.getSnapshot().providers).toEqual(['google', 'azure']);
});

it.each(['google', 'azure'])('uses a fixed callback and minimal scope for %s', async provider => {
  const auth = { signInWithOAuth: vi.fn(async () => ({ error: null })) };
  const model = createOAuthModel(auth, settings, available, 'http://localhost:3000'); await model.start();
  await model.signIn('unconfigured-provider'); expect(auth.signInWithOAuth).not.toHaveBeenCalled();
  await model.signIn(provider);
  expect(auth.signInWithOAuth).toHaveBeenCalledExactlyOnceWith({ provider, options: {
    redirectTo: 'http://localhost:3000/access/callback', ...(provider === 'azure' ? { scopes: 'email' } : {}),
  } });
  await model.signIn(provider); expect(auth.signInWithOAuth).toHaveBeenCalledTimes(1);
});

it('does not expose disabled providers or provider configuration errors', async () => {
  const auth = { signInWithOAuth: vi.fn() };
  const model = createOAuthModel(auth, settings, async () => ({ ok: false }), 'http://localhost:3000');
  await model.start(); await model.signIn('google');
  expect(model.getSnapshot().providers).toEqual([]);
  expect(auth.signInWithOAuth).not.toHaveBeenCalled();
});

it('reports provider rejection neutrally and permits retry', async () => {
  const auth = { signInWithOAuth: vi.fn(async () => ({ error: new Error('private-provider-detail') })) };
  const model = createOAuthModel(auth, settings, available, 'https://uio.example.test'); await model.start();
  await model.signIn('google');
  expect(model.getSnapshot().message).toBe(oauthMessage);
  expect(model.getSnapshot().redirecting).toBe(false);
});
