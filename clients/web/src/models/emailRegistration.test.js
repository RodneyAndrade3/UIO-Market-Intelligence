import { expect, it, vi } from 'vitest';
import { createRegistration, emailCallback, readEmailReturn } from './emailRegistration.js';
import { createAuthModel } from './authModel.js';

const env = { VITE_EMAIL_REGISTRATION: 'true' };
const web = 'https://ui.example.test';
const callback = web + '/access/confirmed';

it('requires opt-in and a secure web return, including in the native shells', () => {
  expect(emailCallback({}, false, web)).toBeNull();
  expect(emailCallback(env, true, web)).toBeNull();
  expect(emailCallback(env, false, 'http://untrusted.test')).toBeNull();
  expect(emailCallback(env, false, web)).toBe(callback);
  expect(emailCallback({ ...env, VITE_REGISTRATION_WEB_ORIGIN: web }, true)).toBe(callback);
  expect(emailCallback({ ...env, VITE_REGISTRATION_WEB_ORIGIN: web + '/other' }, true)).toBeNull();
});

it.each(['?code=one', '?error=access_denied&error_code=otp_expired', '?code=x&code=y', '#access_token=abc'])(
  'scrubs email returns without opening a session %s', suffix => {
    const replaceState = vi.fn();
    const message = readEmailReturn({ href: callback + suffix }, { replaceState });
    expect(replaceState).toHaveBeenCalledWith(null, '', '/');
    expect(message).toContain(suffix === '?code=one' ? 'Si confirmaste' : 'ya se usó');
    expect(readEmailReturn({ href: web + '/access/callback?code=x' }, { replaceState })).toBe('');
    expect(replaceState).toHaveBeenCalledTimes(1);
  });

it('does not disclose existing users and refuses an unconfirmed automatic session', async () => {
  const auth = { signUp: vi.fn().mockResolvedValueOnce({ data: { session: null } })
    .mockResolvedValueOnce({ error: { code: 'user_already_exists' } })
    .mockResolvedValueOnce({ data: { session: {} } }), signOut: vi.fn() };
  const register = createRegistration(auth, callback);
  for (const expected of [true, true, false]) expect(await register(' owner@example.test ', 'sample')).toBe(expected);
  expect(auth.signUp).toHaveBeenCalledWith({ email: 'owner@example.test', password: 'sample', options: { emailRedirectTo: callback } });
  expect(auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
});

const session = { access_token: 'isolated-token', expires_at: Math.floor(Date.now() / 1000) + 300 };
const reply = status => ({ status, ok: status === 200, json: async () => ({ accountId: 'isolated', roles: ['STUDY_OWNER'] }) });
function fixture(statuses, initial = null) {
  const request = vi.fn(async () => reply(statuses.shift()));
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: initial } }),
    signInWithPassword: async () => ({ data: { session } }), signOut: async () => ({}),
  };
  const model = createAuthModel(auth, request, globalThis, { emailEnrollment: true, accountEndpoint: web + '/api/v1/account' });
  return { model, request };
}

it.each([
  [[200], 'authenticated', 1], [[401, 204, 200], 'authenticated', 3], [[401, 204, 401], 'anonymous', 3],
  [[403], 'anonymous', 1], [[503], 'anonymous', 1], [[401, 403], 'anonymous', 2], [[401, 500], 'anonymous', 2],
])('requires MS-01 approval for password login %j', async (statuses, expected, count) => {
  const { model, request } = fixture(statuses);
  await model.signIn('owner@example.test', 'sample');
  expect(model.getSnapshot().status).toBe(expected);
  expect(request).toHaveBeenCalledTimes(count);
  if (count > 1) expect(request.mock.calls[1]).toEqual([web + '/api/v1/account/enrollment',
    expect.objectContaining({ method: 'POST', credentials: 'omit', redirect: 'error',
      headers: { Authorization: 'Bearer isolated-token' } })]);
  model.stop();
});

it('never tries to enroll from a restored or OAuth session', async () => {
  const { model, request } = fixture([401], session);
  await model.start();
  expect(request).toHaveBeenCalledTimes(1);
  expect(model.getSnapshot().status).toBe('anonymous');
  model.stop();
});

it('ignores enrollment completion after sign-out', async () => {
  const { model, request } = fixture([]);
  let release;
  request.mockResolvedValueOnce(reply(401)).mockImplementationOnce(() => new Promise(resolve => { release = resolve; }));
  const pending = model.signIn('owner@example.test', 'sample');
  await vi.waitFor(() => expect(request).toHaveBeenCalledTimes(2));
  await model.signOut();
  release(reply(204));
  await pending;
  expect(request).toHaveBeenCalledTimes(2);
  expect(model.getSnapshot().status).toBe('anonymous');
  model.stop();
});
