import { it, expect, vi } from 'vitest';
import { createInvitationModel, readInvitation } from './invitationModel.js';

const hash = 'isolated_invitation_hash_for_tests';
function fixture(tokenHash = hash) {
  const auth = {
    verifyOtp: vi.fn(async () => ({ data: { session: { access_token: 'isolated-invite-test-only' }, user: { id: 'test-user' } }, error: null })),
    setSession: vi.fn(async () => ({ data: { session: {} }, error: null })),
    getUser: vi.fn(async () => ({ data: { user: { email: 'invited@example.test', email_confirmed_at: '2026-01-01T00:00:00Z' } }, error: null })),
    updateUser: vi.fn(async () => ({ error: null })),
    signOut: vi.fn(async () => ({ error: null })),
  };
  return { auth, model: createInvitationModel(auth, { tokenHash }) };
}

it('reads only an invitation token hash and removes credentials from the URL', () => {
  const history = { replaceState: vi.fn() };
  expect(readInvitation({ href: `http://localhost/access/invite?token_hash=${hash}&type=invite` }, history)).toEqual({ tokenHash: hash });
  expect(history.replaceState).toHaveBeenCalledWith(null, '', '/access/invite');
  expect(readInvitation({ href: `http://localhost/access/invite?token_hash=${hash}&type=recovery` }, history)).toEqual({ tokenHash: null });
  expect(readInvitation({ href: 'http://localhost/access/invite#access_token=isolated-test-only' }, history)).toEqual({ tokenHash: null });
  expect(readInvitation({ href: 'http://localhost/?token_hash=untrusted' }, history)).toBeNull();
  expect(history.replaceState).toHaveBeenLastCalledWith(null, '', '/');
});

it('captures default provider invitation fragments in memory and scrubs the URL', () => {
  const history = { replaceState: vi.fn() };
  const invitation = readInvitation({ href: 'http://localhost/#type=invite&access_token=isolated-invite-test-only&refresh_token=isolated-refresh-test-only' }, history);
  expect(invitation).toEqual({ session: { access_token: 'isolated-invite-test-only', refresh_token: 'isolated-refresh-test-only' } });
  expect(history.replaceState).toHaveBeenCalledExactlyOnceWith(null, '', '/access/invite');
  expect(readInvitation({ href: 'http://localhost/#type=recovery&access_token=isolated-test-only' }, history)).toBeNull();
});

it('validates default invitation identity with Supabase before enabling enrollment', async () => {
  const f = fixture();
  const session = { access_token: 'isolated-invite-test-only', refresh_token: 'isolated-refresh-test-only' };
  const model = createInvitationModel(f.auth, { session });
  await model.start();
  expect(f.auth.setSession).toHaveBeenCalledExactlyOnceWith(session);
  expect(f.auth.getUser).toHaveBeenCalledTimes(1);
  expect(model.getSnapshot()).toEqual({ status: 'ready', message: '', email: 'invited@example.test' });
  expect(f.auth.verifyOtp).not.toHaveBeenCalled();
});

it('rejects a session that fails provider validation or has unconfirmed email', async () => {
  const f = fixture();
  f.auth.getUser.mockResolvedValue({ data: { user: { email: 'unconfirmed@example.test' } }, error: null });
  const model = createInvitationModel(f.auth, { session: { access_token: 'isolated-test-only', refresh_token: 'isolated-test-only' } });
  await model.start();
  expect(model.getSnapshot().status).toBe('invalid');
  await model.savePassword('isolated-test-password');
  expect(f.auth.updateUser).not.toHaveBeenCalled();
});

it.each(['session', 'user'])('fails closed when provider %s validation rejects an invitation', async rejected => {
  const f = fixture();
  if (rejected === 'session') f.auth.setSession.mockResolvedValue({ data: {}, error: new Error('invalid session') });
  else f.auth.getUser.mockResolvedValue({ data: {}, error: new Error('invalid identity') });
  const model = createInvitationModel(f.auth, { session: { access_token: 'isolated-test-only', refresh_token: 'isolated-test-only' } });
  await model.start();
  expect(model.getSnapshot().status).toBe('invalid');
  await model.savePassword('isolated-test-password');
  expect(f.auth.updateUser).not.toHaveBeenCalled();
  if (rejected === 'session') expect(f.auth.getUser).not.toHaveBeenCalled();
});

it('verifies a one-use invitation once across StrictMode remounts', async () => {
  const f = fixture();
  const first = f.model.start(); f.model.stop(); const second = f.model.start();
  await Promise.all([first, second]);
  expect(f.auth.verifyOtp).toHaveBeenCalledExactlyOnceWith({ token_hash: hash, type: 'invite' });
  expect(f.model.getSnapshot().status).toBe('ready');
  expect(JSON.stringify(f.model.getSnapshot())).not.toContain(hash);
  expect(JSON.stringify(f.model.getSnapshot())).not.toContain('isolated-invite-test-only');
});

it.each([null, 'provider-error', 'network-error'])('rejects missing or invalid invitations: %s', async reason => {
  const f = fixture(reason === null ? null : hash);
  if (reason === 'provider-error') f.auth.verifyOtp.mockResolvedValue({ data: {}, error: new Error('private-provider-detail') });
  if (reason === 'network-error') f.auth.verifyOtp.mockRejectedValue(new Error('offline'));
  await f.model.start();
  expect(f.model.getSnapshot().status).toBe('invalid');
  await f.model.savePassword('isolated-test-password');
  expect(f.auth.updateUser).not.toHaveBeenCalled();
});

it('delegates password enrollment to Supabase and revokes the activation session', async () => {
  const f = fixture(); await f.model.start(); await f.model.savePassword('isolated-test-password');
  expect(f.auth.updateUser).toHaveBeenCalledExactlyOnceWith({ password: 'isolated-test-password' });
  expect(f.auth.signOut).toHaveBeenCalledExactlyOnceWith({ scope: 'local' });
  expect(f.model.getSnapshot().status).toBe('complete');
  expect(JSON.stringify(f.model.getSnapshot())).not.toContain('isolated-test-password');
});

it('handles password enrollment failure without exposing provider details', async () => {
  const f = fixture(); await f.model.start();
  f.auth.updateUser.mockResolvedValue({ error: new Error('private-provider-detail') });
  await f.model.savePassword('isolated-test-password');
  expect(f.model.getSnapshot().status).toBe('ready');
  expect(f.model.getSnapshot().message).not.toContain('private-provider-detail');
  expect(f.auth.signOut).not.toHaveBeenCalled();
});

it('reports unsuccessful activation-session revocation honestly', async () => {
  const f = fixture(); await f.model.start();
  f.auth.signOut.mockResolvedValue({ error: new Error('offline') });
  await f.model.savePassword('isolated-test-password');
  expect(f.model.getSnapshot().status).toBe('complete');
  expect(f.model.getSnapshot().message).toContain('no pudo confirmarse');
});

it('ignores a verification response after leaving the invitation view', async () => {
  const f = fixture(); let finish;
  f.auth.verifyOtp.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
  const pending = f.model.start(); f.model.stop();
  finish({ data: { session: {}, user: {} }, error: null }); await pending;
  expect(f.model.getSnapshot().status).toBe('loading');
});
