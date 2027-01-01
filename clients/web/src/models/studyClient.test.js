import { expect, it, vi } from 'vitest';
import { createStudyClient, dashboardData } from './studyClient.js';
import { createAuthModel } from './authModel.js';

const id = '00000000-0000-4000-8000-000000000001';
const session = { expires_at: Date.now() / 1000 + 300, access_token: 'isolated' };
const ok = value => ({ ok: true, json: async () => value });
const scope = { revision: { studyVersion: 2, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const adapter = request => createStudyClient(request, 'https://api.example.test/api/v1/account', session, () => true, vi.fn());

it('derives actionable tasks only from pending visible records', () => {
  const data = dashboardData({ scope, locations: { items: [{ decision: 'PENDING' }, { decision: 'ACCEPTED' }] },
    evidence: { items: [{ type: 'PRICE', review: 'VERIFIED' }, { type: 'SUPPLIER', review: 'PENDING' }] } });
  expect(data.tasks.map(t => t.label)).toEqual(['Validar 1 local', 'Revisar 1 cotización']);
  expect(data.metrics.map(([n]) => n)).toEqual([2, 1, 1]);
  expect(data.partial).toBe(false);
});

it('keeps an unavailable evidence feed distinct from a successful empty search', async () => {
  const client = adapter(async url => {
    if (url.endsWith('/items')) return { ok: false, status: 503 };
    return ok(url.endsWith('/scope') ? scope : { items: [] });
  });
  const data = dashboardData(await client.summary(id));
  expect(data.partial).toBe(true);
  expect(data.metrics.map(([n]) => n)).toEqual([0, undefined, undefined]);
});

it('keeps study credentials on the approved API and binds reviews to the study and item revisions', async () => {
  const request = vi.fn(async () => ok({}));
  const client = adapter(request);
  await client.review(id, scope, { id, version: 3, type: 'PRICE' }, true, 'Receipt', 'key');
  const [url, options] = request.mock.calls[0];
  expect(url).toBe('https://api.example.test/api/v1/studies/' + id + '/evidence/items/' + id + '/review');
  expect(options).toMatchObject({ redirect: 'error', credentials: 'omit', cache: 'no-store', method: 'POST',
    headers: { Authorization: 'Bearer isolated', 'X-Study-Version': '2', 'X-Study-Control-Epoch': '1',
      'X-Study-Scope': 'synthetic:quito-pilot', 'X-Study-Scope-Version': '1' } });
  expect(JSON.parse(options.body)).toEqual({ expectedVersion: 3, decision: 'VERIFY', reason: 'Receipt' });
  expect(() => client.evidence(id, { id: '../other' })).toThrow();
  expect(request).toHaveBeenCalledTimes(1);
});

it('sends the same key when retrying a creation and never accepts ownership from the form', async () => {
  const request = vi.fn(async () => ok({ id }));
  const client = adapter(request);
  for (let i = 0; i < 2; i++) await client.create({ businessIdea: 'Café', objective: 'Comparar' }, 'retry');
  for (const [url, options] of request.mock.calls) {
    expect(url).toBe('https://api.example.test/api/v1/studies');
    expect(options.headers['Idempotency-Key']).toBe('retry');
    expect(JSON.parse(options.body)).toEqual({ businessIdea: 'Café', objective: 'Comparar',
      geographicReference: 'synthetic:quito-pilot', geographicVersion: 1 });
  }
});

it('discards in-flight data after sign-out and prevents stale actions', async () => {
  let resolve;
  const auth = { onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session } }), signOut: async () => ({}) };
  const request = vi.fn().mockResolvedValueOnce(ok({ accountId: id, roles: ['STUDY_OWNER'] }))
    .mockImplementationOnce(() => new Promise(done => { resolve = done; }));
  const model = createAuthModel(auth, request);
  await model.start();
  const old = model.studies;
  const late = old.list(0);
  await model.signOut();
  resolve(ok({ studies: [] }));
  await expect(late).rejects.toThrow('sesión');
  await expect(old.list(0)).rejects.toThrow('sesión');
  expect(model.studies).toBeUndefined();
  expect(request).toHaveBeenCalledTimes(2);
  model.stop();
});

it('rejects the custom location before sending a request when disabled', async () => {
  vi.stubEnv('VITE_OWNER_LOCATIONS', 'false');
  try {
    const request = vi.fn();
    const client = adapter(request);
    expect(client.ownerLocations).toBe(false);
    await expect(client.create({ location: { latitude: -0.2, longitude: -78.5, radiusM: 750 } }, 'x'))
      .rejects.toThrow('no está habilitada');
    expect(request).not.toHaveBeenCalled();
  } finally { vi.unstubAllEnvs(); }
});

it('requires valid owner coordinates and never retries a failed custom location as a pilot', async () => {
  vi.stubEnv('VITE_OWNER_LOCATIONS', 'true');
  try {
    const request = vi.fn(async () => ({ ok: false, status: 400 }));
    const client = adapter(request);
    const location = { latitude: -0.2, longitude: -78.5, radiusM: 750 };
    for (const invalid of [undefined, null, { ...location, latitude: 8 }, { ...location, radiusM: 3001 }]) {
      await expect(client.create({ location: invalid }, 'x')).rejects.toThrow(invalid === undefined ? 'Elige una ubicaci�n' : 'fuera de rango');
    }
    await expect(client.create({ location: { ...location, label: 'Local only' } }, 'x')).rejects.toThrow();
    expect(request).toHaveBeenCalledTimes(1);
    expect(JSON.parse(request.mock.calls[0][1].body)).toEqual({
      location, geographicVersion: 1, geographicReference: 'owner:quito',
    });
  } finally { vi.unstubAllEnvs(); }
});
