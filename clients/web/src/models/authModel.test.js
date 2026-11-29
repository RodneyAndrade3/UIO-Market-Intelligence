import { describe, it, expect, vi, afterEach } from 'vitest';
import { createAuthModel, messages } from './authModel.js';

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

describe('session boundary', () => {
  it('requires MS-01 acceptance before showing the protected view', async () => {
    const f = fixture();
    await f.model.start();
    expect(f.model.getSnapshot().status).toBe('anonymous');
    await f.model.signIn('invited@example.test', 'test-only-password');
    expect(f.auth.signInWithPassword).toHaveBeenCalledWith({ email: 'invited@example.test', password: 'test-only-password' });
    expect(f.request).toHaveBeenCalledWith('/api/v1/account', expect.objectContaining({ cache: 'no-store', headers: { Authorization: 'Bearer isolated-client-test-token' } }));
    expect(f.model.getSnapshot()).toEqual({ status: 'authenticated', account: { accountId: 'test-account', roles: ['STUDY_OWNER'] }, message: '' });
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
    expect(f.model.getSnapshot()).toEqual({ status: 'anonymous', account: null, message: messages.signOut });
    f.model.stop();
  });
  it('fails closed when the account service is unreachable', async () => {
    const f = fixture(session()); f.request.mockRejectedValue(new Error('offline'));
    await f.model.start();
    expect(f.model.getSnapshot().message).toBe(messages.unavailable);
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
    oldResult({ data: { session: session() }, error: null }); await old;
    expect(f.request).toHaveBeenCalledTimes(1);
    expect(f.model.getSnapshot().status).toBe('authenticated');
    f.model.stop();
  });
});
