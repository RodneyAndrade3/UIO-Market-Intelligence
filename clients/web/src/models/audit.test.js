import { it, expect, vi } from 'vitest';
import { auditClient } from './audit.js';

const fact = { eventId: crypto.randomUUID(), actorId: crypto.randomUUID(), action: 'READ', resourceKind: 'STUDY',
  resourceId: crypto.randomUUID(), environment: 'LOCAL', result: 'SUCCESS', occurredAt: '2026-12-01T10:00:00.123456Z',
  correlationId: crypto.randomUUID() };
const response = (data, status = 200) => ({ status, json: async () => data });
const grant = response({ available: true });
const client = (request, valid = () => true, expire = vi.fn()) =>
  auditClient(request, '/api/v1/account', { access_token: 'fixture' }, valid, expire);

it('rechecks the grant and fetches only the named event with the current bearer', async () => {
  const request = vi.fn().mockResolvedValueOnce(grant).mockResolvedValueOnce(response(fact));
  expect(await client(request).lookup(fact.eventId)).toEqual({ fact });
  expect(request.mock.calls.map(([url]) => url)).toEqual(['/api/v1/audit/access', '/api/v1/audit/events/' + fact.eventId]);
  for (const [, options] of request.mock.calls) expect(options).toMatchObject({
    method: 'GET', cache: 'no-store', referrerPolicy: 'no-referrer', credentials: 'omit', redirect: 'error',
    headers: { Authorization: 'Bearer fixture' },
  });
});
it.each([{}, { available: 'true' }, { available: true, extra: 1 }, { available: false }])(
  'requires an explicit access response', async value => {
    const request = vi.fn().mockResolvedValue(response(value));
    expect(await client(request).lookup(fact.eventId)).toEqual({ denied: true });
    expect(request).toHaveBeenCalledTimes(1);
  });
it.each([{ eventId: crypto.randomUUID() }, { environment: 'OTHER' }, { environment: 'QA' }, { result: 'UNKNOWN' }, { occurredAt: '2025-02-31T10:00:00Z' },
  { actorId: 'name' }, { resourceKind: 'constructor' }, { action: 'DELETE' }, { attributes: {} }])(
  'rejects an unverified event', async bad => {
    const request = vi.fn().mockResolvedValueOnce(grant).mockResolvedValueOnce(response({ ...fact, ...bad }));
    await expect(client(request).lookup(fact.eventId)).rejects.toThrow(/verificar/);
  });
it('hides access on expiry and discards a result after changing session', async () => {
  const expire = vi.fn();
  const expired = vi.fn().mockResolvedValue(response(null, 401));
  expect(await client(expired, () => true, expire).available()).toBe(false);
  expect(expire).toHaveBeenCalledOnce();
  let current = true;
  const request = vi.fn().mockResolvedValueOnce(grant).mockImplementationOnce(async () => {
    current = false;
    return response(fact);
  });
  expect(await client(request, () => current).lookup(fact.eventId)).toEqual({ missing: true });
});
it('never sends noncanonical input or a cancelled request', async () => {
  const request = vi.fn();
  expect(await client(request).lookup(fact.eventId + '?')).toEqual({ invalid: true });
  expect(await client(request).lookup(fact.eventId, AbortSignal.abort())).toEqual({ denied: true });
  expect(request).not.toHaveBeenCalled();
});

it('requires the configured QA environment and rejects local data in that build', async () => {
  vi.stubEnv('VITE_AUDIT_ENVIRONMENT', 'QA');
  try {
    const qa = { ...fact, environment: 'QA' };
    const request = vi.fn().mockResolvedValueOnce(grant).mockResolvedValueOnce(response(qa))
      .mockResolvedValueOnce(grant).mockResolvedValueOnce(response(fact));
    const api = client(request);
    expect(await api.lookup(fact.eventId)).toEqual({ fact: qa });
    await expect(api.lookup(fact.eventId)).rejects.toThrow(/verificar/);
  } finally {
    vi.unstubAllEnvs();
  }
});
