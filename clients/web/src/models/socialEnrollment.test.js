import { afterEach, expect, it, vi } from 'vitest';
import { createOAuthStorage } from './oauthStorage.js';
import { createOAuthModel, initializeOAuth, readOAuthCallback } from './oauthModel.js';
import { createAuthModel } from './authModel.js';

afterEach(() => { sessionStorage.clear(); vi.useRealTimers(); });

const owner = {
  access_token: 'synthetic-bearer', expires_at: Date.now() / 1000 + 300,
  user: { id: 'test-subject', user_metadata: { provider: 'google' } },
};
const approved = { ok: true, status: 200, json: async () => ({ accountId: 'owner', roles: ['STUDY_OWNER'] }) };
const unknown = { ok: false, status: 401 };

async function begin(provider = 'google', error = null) {
  const first = createOAuthStorage('project', sessionStorage, () => 0);
  const auth = { signInWithOAuth: async () => {
    first.storage.setItem(first.storageKey + '-code-verifier', 'test-verifier');
    return { error };
  } };
  const settings = { url: 'https://project.example.test', key: 'public-test-key', attempt: first.attempt };
  const available = async () => ({ ok: true, json: async () => ({ external: { google: true, azure: true } }) });
  const oauth = createOAuthModel(auth, settings, available, 'https://app.example.test');
  await oauth.start();
  await oauth.signIn(provider);
  oauth.stop();
}

async function complete({ code = '?code=example&provider=google', now = 1, enabled = true, microsoftEnrollment = false, session = owner,
  exchangeError = null, initialResponse = unknown, postStatus = 204 } = {}) {
  const next = createOAuthStorage('project', sessionStorage, () => now);
  const callback = readOAuthCallback({ href: 'https://app.example.test/access/callback' + code }, { replaceState() {} });
  let event;
  const auth = {
    exchangeCodeForSession: vi.fn(async () => ({ data: { session: owner }, error: exchangeError })),
    getSession: async () => ({ data: { session } }),
    onAuthStateChange: callback => { event = callback; return { data: { subscription: { unsubscribe() {} } } }; },
  };
  const initialization = initializeOAuth(auth, callback, next.attempt);
  const request = vi.fn().mockResolvedValueOnce(initialResponse).mockResolvedValueOnce({ status: postStatus })
    .mockResolvedValueOnce(approved).mockResolvedValue(unknown);
  const model = createAuthModel(auth, request, globalThis, { initialization, googleEnrollment: enabled, microsoftEnrollment, emailEnrollment: true });
  const first = model.start(); model.stop();
  await Promise.all([first, model.start()]);
  return { auth, model, request, refresh: () => event('TOKEN_REFRESHED', owner) };
}

it('enrolls after a correlated Google callback only once and requires an approved second lookup', async () => {
  vi.useFakeTimers();
  await begin();
  const { model, auth, request, refresh } = await complete();
  expect(auth.exchangeCodeForSession).toHaveBeenCalledTimes(1);
  const lookup = { headers: { Authorization: 'Bearer synthetic-bearer' }, cache: 'no-store' };
  expect(request.mock.calls).toEqual([
    ['/api/v1/account', lookup],
    ['/api/v1/account/enrollment', { ...lookup, method: 'POST', credentials: 'omit', redirect: 'error' }],
    ['/api/v1/account', lookup],
  ]);
  expect(model.getSnapshot().status).toBe('authenticated');
  expect(JSON.stringify(sessionStorage)).not.toContain('synthetic-bearer');
  refresh(); await vi.advanceTimersByTimeAsync(0);
  expect(model.getSnapshot().status).toBe('anonymous');
  model.stop(); await model.start(); model.stop();
  expect(request).toHaveBeenCalledTimes(5);
  const replay = await complete();
  expect(replay.request).toHaveBeenCalledTimes(1);
  expect(replay.model.getSnapshot().account).toBeNull();
  replay.model.stop();
});

it.each(['azure', 'missing', 'expired', 'disabled', 'failed-start', 'other-user', 'new-verifier', 'different-flow'])(
  'keeps only invited login when the Google enrollment condition fails (%s)', async reason => {
    if (reason !== 'missing') await begin(reason === 'azure' ? 'azure' : 'google', reason === 'failed-start' ? new Error() : null);
    if (reason === 'new-verifier') {
      const fresh = createOAuthStorage('project', sessionStorage, () => 1);
      fresh.storage.setItem(fresh.storageKey + '-code-verifier', 'email-verifier');
    }
    const { model, request } = await complete({
      code: reason === 'different-flow' ? '?code=x&sb_flow_id=other' : undefined,
      now: reason === 'expired' ? 600001 : 2, enabled: reason !== 'disabled',
      session: reason === 'other-user' ? { ...owner, user: { id: 'other-subject' } } : owner,
    });
    expect(request).toHaveBeenCalledTimes(1);
    expect(model.getSnapshot().account).toBeNull();
    model.stop();
  }
);

it.each([
  ['azure', true, 'authenticated'], ['azure', false, 'anonymous'], ['google', true, 'anonymous'],
])('enables %s independently with Microsoft enrollment %s', async (provider, microsoftEnrollment, expected) => {
  await begin(provider);
  // The query string and editable metadata deliberately claim Google.
  const { model, request } = await complete({ enabled: false, microsoftEnrollment });
  expect(model.getSnapshot().status).toBe(expected);
  expect(request).toHaveBeenCalledTimes(expected === 'authenticated' ? 3 : 1);
  model.stop();
});

it.each(['?error=access_denied', '?code=one&code=two'])('cancels Microsoft enrollment for %s', async code => {
  await begin('azure');
  const { model, request } = await complete({ code, microsoftEnrollment: true });
  expect(request).not.toHaveBeenCalled();
  model.stop();
  const replay = await complete({ microsoftEnrollment: true });
  expect(replay.request).toHaveBeenCalledTimes(1);
  replay.model.stop();
});

it.each(['google', 'azure'])('preserves the existing approved %s login', async provider => {
  await begin(provider);
  const { model, request } = await complete({ initialResponse: approved });
  expect(model.getSnapshot().status).toBe('authenticated');
  expect(request).toHaveBeenCalledTimes(1);
  model.stop();
});

it.each(['cancelled', 'exchange-error'])('consumes the attempt even on %s', async reason => {
  await begin();
  const { model, request } = await complete(reason === 'cancelled' ? { code: '?error=access_denied' } :
    { exchangeError: new Error('private-provider-detail') });
  expect(request).not.toHaveBeenCalled();
  expect(model.getSnapshot().message).not.toContain('private-provider-detail');
  model.stop();
  const retry = await complete();
  expect(retry.request).toHaveBeenCalledTimes(1);
  retry.model.stop();
});

it.each([403, 500])('rejects enrollment response %i without private access', async postStatus => {
  await begin();
  const { model, request } = await complete({ postStatus });
  expect(request).toHaveBeenCalledTimes(2);
  expect(model.getSnapshot().account).toBeNull();
  model.stop();
});
