import { describe, it, expect, vi, afterEach } from 'vitest';
import { createAuthModel, messages } from './authModel.js';
import { resolveNativeAccountEndpoint } from './accountEndpoint.js';

const session = () => ({ access_token: 'isolated-client-test-token', expires_at: Math.floor(Date.now() / 1000) + 300 });
const response = (status = 200) => ({ ok: status === 200, status, json: async () => ({ accountId: 'test-account', roles: ['STUDY_OWNER'] }) });
function fixture(initial = null) {
  let callback;
  const auth = {
    onAuthStateChange: vi.fn(fn => { callback = fn; return { data: { subscription: { unsubscribe: vi.fn() } } }; }),
    getSession: vi.fn(async () => ({ data: { session: initial }, error: null })),
    signInWithPassword: vi.fn(async () => ({ data: { session: session() }, error: null })),
    signOut: vi.fn(async () => ({ error: null })),
  };
  const request = vi.fn(async () => response());
  const model = createAuthModel(auth, request);
  return { auth, request, model, event: (event, value) => callback(event, value) };
}
afterEach(() => vi.useRealTimers());

describe('native account endpoint', () => {
  it.each([
    undefined,
    '',
    'http://gateway.example.test',
    '//gateway.example.test',
    'https://name:secret@gateway.example.test',
    'https://gateway.example.test/ui',
    'https://gateway.example.test/?token=example',
    'https://gateway.example.test/#fragment',
  ])('rejects an invalid API origin (%s)', origin => {
    expect(() => resolveNativeAccountEndpoint(origin)).toThrow(/VITE_API_ORIGIN/);
  });

  it('authenticates only after the HTTPS account check succeeds', async () => {
    const f = fixture(session());
    const accountEndpoint = resolveNativeAccountEndpoint('https://gateway.example.test/');
    const model = createAuthModel(f.auth, f.request, globalThis, { accountEndpoint });
    await model.start();
    expect(f.request).toHaveBeenCalledWith('https://gateway.example.test/api/v1/account', {
      headers: { Authorization: 'Bearer isolated-client-test-token' },
      cache: 'no-store',
      redirect: 'error',
      credentials: 'omit',
    });
    expect(model.getSnapshot().status).toBe('authenticated');
    model.stop();
  });

  it.each([undefined, 403])('keeps protected content hidden after a rejected request (%s)', async status => {
    const f = fixture(session());
    if (status === undefined) f.request.mockRejectedValue(new TypeError('Redirect was not followed'));
    else f.request.mockResolvedValue(response(status));
    const accountEndpoint = resolveNativeAccountEndpoint('https://gateway.example.test');
    const model = createAuthModel(f.auth, f.request, globalThis, { accountEndpoint });
    await model.start();
    expect(model.getSnapshot()).toMatchObject({ status: 'anonymous', account: null });
    model.stop();
  });
});

describe('session boundary', () => {
  it('waits for OAuth completion and still requires MS-01 approval', async () => {
    const f = fixture(session()); let finish;
    const initialization = new Promise(resolve => { finish = resolve; });
    const model = createAuthModel(f.auth, f.request, globalThis, { initialization });
    const pending = model.start();
    expect(model.getSnapshot().status).toBe('loading');
    expect(f.request).not.toHaveBeenCalled();
    finish(true); await pending;
    expect(model.getSnapshot().status).toBe('authenticated');
    expect(f.request).toHaveBeenCalledTimes(1); model.stop();
  });
  it('rejects unsuccessful OAuth and accounts that MS-01 does not approve', async () => {
    const f = fixture(session());
    const failed = createAuthModel(f.auth, f.request, globalThis, { initialization: Promise.resolve(false) });
    await failed.start();
    expect(failed.getSnapshot().message).toBe(messages.oauth);
    expect(f.request).not.toHaveBeenCalled(); failed.stop();
    f.request.mockResolvedValue(response(401));
    const denied = createAuthModel(f.auth, f.request, globalThis, { initialization: Promise.resolve(true) });
    await denied.start(); expect(denied.getSnapshot().account).toBeNull();
    expect(denied.getSnapshot().message).toBe(messages.rejected); denied.stop();
  });
  it('does not replace a callback error with an initial provider event', async () => {
    vi.useFakeTimers(); const f = fixture();
    const model = createAuthModel(f.auth, f.request, globalThis, { initialization: Promise.resolve(false) });
    await model.start(); f.event('INITIAL_SESSION', null); await vi.advanceTimersByTimeAsync(0);
    expect(model.getSnapshot().message).toBe(messages.oauth); model.stop();
  });
  it('requires MS-01 acceptance before showing the protected view', async () => {
    const f = fixture();
    await f.model.start();
    expect(f.model.getSnapshot().status).toBe('anonymous');
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.auth.signInWithPassword).toHaveBeenCalledWith({ email: 'invited@example.test', password: 'test-only-password' });
    expect(f.request).toHaveBeenCalledWith('/api/v1/account', expect.objectContaining({ cache: 'no-store', headers: { Authorization: 'Bearer isolated-client-test-token' } }));
    expect(f.model.getSnapshot()).toEqual({ status: 'authenticated', account: { accountId: 'test-account', roles: ['STUDY_OWNER'] }, message: '', canSignOut: true });
    expect(JSON.stringify(f.model.getSnapshot())).not.toContain('token');
    f.model.stop();
  });
  it('uses a neutral error for invalid credentials without retaining the password', async () => {
    const f = fixture(); await f.model.start();
    f.auth.signInWithPassword.mockResolvedValue({ data: {}, error: { message: 'private-provider-detail' } });
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.model.getSnapshot().message).toBe(messages.invalid);
    expect(f.request).not.toHaveBeenCalled();
    f.model.stop();
  });
  it.each([401, 403, 503])('fails closed on account endpoint status %i', async status => {
    const f = fixture(session()); f.request.mockResolvedValue(response(status));
    await f.model.start();
    expect(f.model.getSnapshot().account).toBeNull();
    expect(f.model.getSnapshot().status).toBe('anonymous');
    f.model.stop();
  });
  it('handles expired sessions and expires a visible session at its deadline', async () => {
    vi.useFakeTimers();
    const f = fixture({ ...session(), expires_at: Math.floor(Date.now() / 1000) - 1 });
    await f.model.start();
    expect(f.request).not.toHaveBeenCalled();
    expect(f.model.getSnapshot().message).toBe(messages.expired);
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.model.getSnapshot().status).toBe('authenticated');
    await vi.advanceTimersByTimeAsync(301000);
    expect(f.model.getSnapshot().account).toBeNull();
    expect(f.model.getSnapshot().message).toBe(messages.expired);
    f.model.stop();
  });
  it('rechecks renewed tokens and handles provider sign-out', async () => {
    vi.useFakeTimers(); const f = fixture(session()); await f.model.start();
    f.event('TOKEN_REFRESHED', session()); await vi.advanceTimersByTimeAsync(0);
    expect(f.request).toHaveBeenCalledTimes(2);
    f.event('SIGNED_OUT', null);
    expect(f.model.getSnapshot().account).toBeNull();
    f.model.stop();
  });
  it('does not restore access when password authentication completes after SIGNED_OUT', async () => {
    const f = fixture(); await f.model.start(); let finish;
    f.auth.signInWithPassword.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
    const pending = f.model.signIn('invited@example.test', 'test-only-password');
    f.event('SIGNED_OUT', null);
    finish({ data: { session: session() }, error: null }); await pending;
    expect(f.model.getSnapshot().status).toBe('anonymous');
    expect(f.model.getSnapshot().account).toBeNull();
    expect(f.request).not.toHaveBeenCalled();
    // An explicit fresh attempt is allowed after the obsolete operation is discarded.
    f.auth.signInWithPassword.mockResolvedValue({ data: { session: session() }, error: null });
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.model.getSnapshot().status).toBe('authenticated'); f.model.stop();
  });
  it('discards a queued refresh and a pending backend response after SIGNED_OUT', async () => {
    vi.useFakeTimers(); const f = fixture(session()); await f.model.start();
    f.event('TOKEN_REFRESHED', session()); f.event('SIGNED_OUT', null);
    await vi.advanceTimersByTimeAsync(0);
    expect(f.request).toHaveBeenCalledTimes(1);
    expect(f.model.getSnapshot().status).toBe('anonymous'); f.model.stop();
    const g = fixture(session()); let finish;
    g.request.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
    const pending = g.model.start(); await Promise.resolve();
    g.event('SIGNED_OUT', null); finish(response()); await pending;
    expect(g.model.getSnapshot().status).toBe('anonymous'); g.model.stop();
  });
  it('clears protected state immediately and ignores an in-flight response after sign-out', async () => {
    const f = fixture(); await f.model.start();
    let finish;
    f.request.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
    const pending = f.model.signIn('invited@example.test', 'test-only-password');
    await Promise.resolve(); await f.model.signOut();
    expect(f.model.getSnapshot().account).toBeNull();
    expect(f.auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
    finish(response()); await pending;
    expect(f.model.getSnapshot().status).toBe('anonymous');
    f.model.stop();
  });
  it('reports remote sign-out failure without restoring private state', async () => {
    const f = fixture(session()); await f.model.start();
    f.auth.signOut.mockResolvedValue({ error: new Error('network') });
    await f.model.signOut();
    expect(f.model.getSnapshot()).toEqual({ status: 'anonymous', account: null, message: messages.signOut, canSignOut: true });
    f.model.stop();
  });
  it('fails closed when the account service is unreachable', async () => {
    const f = fixture(session()); f.request.mockRejectedValue(new Error('offline'));
    await f.model.start();
    expect(f.model.getSnapshot().message).toBe(messages.unavailable);
    f.model.stop();
  });
  it('allows rejected provider sessions to sign out, including after an unsuccessful password retry', async () => {
    const f = fixture(session()); f.request.mockResolvedValue(response(401));
    await f.model.start();
    expect(f.model.getSnapshot()).toEqual({ status: 'anonymous', account: null, message: messages.rejected, canSignOut: true });
    f.auth.signInWithPassword.mockResolvedValue({ data: {}, error: new Error('test-only-invalid-credentials') });
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.model.getSnapshot().canSignOut).toBe(true);
    await f.model.signOut();
    expect(f.auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
    expect(f.model.getSnapshot()).toEqual({ status: 'anonymous', account: null, message: '', canSignOut: false });
    f.model.stop();
  });
  it('ignores a successful old sign-in after sign-out and a new sign-in attempt', async () => {
    const f = fixture(); await f.model.start();
    let oldResult;
    f.auth.signInWithPassword.mockImplementationOnce(() => new Promise(resolve => { oldResult = resolve; }));
    const old = f.model.signIn('old@example.test', 'test-only-password');
    await f.model.signOut();
    await f.model.signIn('new@example.test', 'test-only-password');
    expect(f.request).toHaveBeenCalledTimes(1);
    f.event('SIGNED_IN', session());
    oldResult({ data: { session: session() }, error: null }); await old;
    await new Promise(resolve => setTimeout(resolve, 0));
    expect(f.request).toHaveBeenCalledTimes(1);
    expect(f.model.getSnapshot().status).toBe('authenticated');
    f.model.stop();
  });
});
