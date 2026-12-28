import { it, expect, vi } from 'vitest';
import { createStudyClient } from './studyClient.js';
import { blank, validated } from './menu.js';
import { collect } from './collect.js';

const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const studyId = uuid(1);
const scope = { revision: { studyVersion: 2, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const rights = { storage: true, display: true, redistribution: true, revoked: false, modelUse: false,
  approvalReference: 'Local synthetic test' };
const sourceId = uuid(2), commandId = uuid(3), targetId = uuid(4);
const source = { rights, details: { method: 'MANUAL' } };
const rows = validated([{ ...blank(), product: 'Café', amount: '0' }], uuid(33));
const attempt = { sourceId, commandId, targetId, source, rows };
const item = evidenceId => ({ evidenceId, evidenceVersion: 2, ownerRecordId: uuid(45) });
const receipt = { studyId, commandId, type: 'PRICE', appliedAt: '2026-11-01T18:00:00Z', receiptId: uuid(5),
  appliedCount: 1, items: [item(targetId)] };

function setup({ currentRights = rights, result = receipt, lost = false, ids, invalid = false } = {}) {
  const verified = new Set();
  let dispatched = false;
  const request = vi.fn(async (url, { headers, method, body }) => {
    const path = url.split('/evidence/')[1];
    const ok = value => ({ ok: true, json: async () => value });
    expect(url).toMatch('https://api.example.test/api/v1/studies/' + studyId + '/evidence/');
    expect(headers).toMatchObject({ Authorization: 'Bearer synthetic', 'X-Study-Version': '2',
      'X-Study-Control-Epoch': '1', 'X-Study-Scope': 'synthetic:quito-pilot', 'X-Study-Scope-Version': '1' });
    if (path.startsWith('sources/')) return ok({ rights });
    if (path.includes('?sourceId=')) {
      expect(method).toBe('PUT');
      expect(headers['Content-Type']).toBe('text/csv');
      expect(body).toContain('Café,Porción,1,unit,USD,0,,');
      return ok(invalid ? { state: 'INVALID', rows: [{ error: 'duplicate' }] } : { state: 'PREPARED' });
    }
    if (path.endsWith('/confirm')) return ok({ state: 'CONFIRMED', evidenceIds: ids });
    if (path.startsWith('items/')) {
      const id = path.split('/')[1];
      if (method === 'PUT') return ok({});
      if (method === 'POST') {
        expect(JSON.parse(body)).toMatchObject({ decision: 'VERIFY', expectedVersion: 1 });
        expect(verified.has(id)).toBe(false);
        verified.add(id);
        return ok({});
      }
      return ok({ currentRights, current: { id, studyId, sourceId, batchId: ids ? targetId : null,
        version: verified.has(id) ? 2 : 1, review: verified.has(id) ? 'VERIFIED' : 'PENDING' } });
    }
    const command = { commandId, targetId, type: result.type };
    if (path.endsWith('/dispatch')) {
      expect(dispatched).toBe(false);
      dispatched = true;
      if (lost) throw new Error('offline');
    } else {
      expect(path).toBe('publications/' + commandId);
      expect(JSON.parse(body)).toEqual({ targetId, importBatch: Boolean(ids) });
    }
    return ok(dispatched ? { ...command, state: 'CONFIRMED', receipt: result } : { ...command, state: 'PENDING' });
  });
  const client = createStudyClient(request, 'https://api.example.test/api/v1/account',
    { access_token: 'synthetic' }, () => true, vi.fn());
  return { client, verified, request };
}

it('resumes a lost response with the same command without verifying or dispatching twice', async () => {
  const { client } = setup({ lost: true });
  await expect(client.publishPrices(studyId, scope, attempt)).rejects.toThrow('offline');
  expect(await client.publishPrices(studyId, scope, attempt)).toEqual(receipt);
});

it('sends a CSV batch as text and verifies every confirmed row before dispatch', async () => {
  const ids = [uuid(10), uuid(11)];
  const { client, verified } = setup({ ids, result: { ...receipt, appliedCount: 2, items: ids.map(item) } });
  const csv = { ...attempt, source: { rights, details: { method: 'CSV' } }, rows: [...rows, { ...rows[0], product: 'Té' }] };
  await client.publishPrices(studyId, scope, csv);
  expect([...verified]).toEqual(ids);
  const bad = setup({ invalid: true });
  await expect(bad.client.publishPrices(studyId, scope, csv)).rejects.toThrow(/duplicados/);
  expect(bad.request).toHaveBeenCalledTimes(2);
});

it('publishes the supplier value and requests the corresponding receipt', async () => {
  const { client, request } = setup({ result: { ...receipt, type: 'SUPPLIER' } });
  const supplier = { name: 'Molino', amount: null, unknownReason: 'Pendiente' };
  await client.publishSupplier(studyId, scope, { ...attempt, supplier });
  expect(JSON.parse(request.mock.calls[1][1].body)).toEqual({ sourceId, value: { supplier } });
});

it('rejects revoked, expired or incomplete rights before verifying or queuing', async () => {
  for (const change of [{ revoked: true }, { validUntil: '2000-01-01T00:00:00Z' }, { redistribution: false },
    { display: false }, { storage: false }, { approvalReference: '' }]) {
    const { client, verified } = setup({ currentRights: { ...rights, ...change } });
    await expect(client.publishPrices(studyId, scope, attempt)).rejects.toThrow(/permiso/);
    expect(verified.size).toBe(0);
  }
});

it('rejects a mismatched or incomplete receipt', async () => {
  for (const change of [{ commandId: uuid(10) }, { studyId: uuid(11) }, { type: 'SUPPLIER' }, { items: [] },
    { items: [item(uuid(21))] }, { appliedCount: 0 }, { items: [{ ...item(targetId), evidenceVersion: 1 }] }]) {
    const { client } = setup({ result: { ...receipt, ...change } });
    await expect(client.publishPrices(studyId, scope, attempt)).rejects.toThrow(/Publicación|publicación/);
  }
});

it('rejects inconsistent price pages even when the total is unchanged', async () => {
  const page = i => ({ studyId, page: i, total: 2, median: 2, items: [{ priceId: uuid(i), revision: 1 }] });
  expect((await collect(page, studyId)).items).toHaveLength(2);
  for (const change of [{ studyId: uuid(3) }, { median: 3 }, { items: page(0).items }, { total: 3 }]) {
    await expect(collect(i => i ? { ...page(i), ...change } : page(0), studyId)).rejects.toThrow();
  }
});
