import { it, expect, vi } from 'vitest';
import { proposal, cost, loadMarket, restriction } from './quotes.js';

const form = { name: ' Test ', input: 'Grano', location: 'Norte', coverage: 'Quito', unit: 'kg',
  amount: '10,25', minimumQuantity: '2', observedOn: '2026-12-01', validThrough: '2026-12-31',
  attribution: 'Test', license: 'Test', reference: 'Test', approvalReference: 'Test' };
const quote = overrides => proposal({ ...form, ...overrides }, '2026-12-03');

it('preserves unknown amounts, explicit zero and the source policy', () => {
  expect(quote({ amount: '0' }).supplier.amount).toBe(0);
  expect(quote({ amount: '', unknownReason: 'Pending' }).supplier.amount).toBeNull();
  expect(quote().source.rights.modelUse).toBe(false);
  expect(quote().supplier.confirmationReference).toBeNull();
  expect(quote({ confirmationReference: 'quote:00000000-0000-4000-8000-000000000123' }).supplier.name).toBe('Test');
});
it('rejects raw contact data, invalid validity, malformed prices and incomplete confirmations', () => {
  for (const change of [{ amount: '' }, { amount: '-5' }, { amount: '3e3' }, { minimumQuantity: '0' },
    { contactReference: 'person@example.test' }, { validThrough: '2025-01-01' }, { observedOn: '2099-01-01' },
    { confirmationReference: 'quote:abc' }, { name: ' ' }, { amount: '', unknownReason: 'Unknown',
      confirmationReference: 'quote:00000000-0000-4000-8000-000000000123' }]) expect(() => quote(change)).toThrow();
});
it('scales a specific serving and keeps the minimum order separate', () => {
  const product = { productId: 'latte', quantity: 250, unit: 'ml' };
  const stats = { ...product, n: 2, median: 0.01, currency: 'USD' };
  const q = { ...quote().supplier, expired: false, verification: 'VERIFIED' };
  expect(cost(q, '0,020', product, stats).minimum).toBe(20.5);
  expect(cost(q, '0,020', product, stats).perServing).toBeCloseTo(.205);
  expect(cost(q, '0,020', product, stats).retail).toBe(2.5);
  expect(cost(q, '0,020', product, { ...stats, n: 1 }).retail).toBeNull();
  expect(cost(q, '0,020', product, { ...stats, unit: 'l' }).retail).toBeNull();
  expect(cost(q, '0', product, stats)).toBeNull();
  expect(restriction({ ...q, expired: true })).toBe('Vencida');
});
const terms = { input: 'grano', kind: 'PUBLISHED_OFFER', coverage: 'Quito', minimumQuantity: 2,
  unit: 'kg', currency: 'USD', conditions: 'Contado', delivery: 'Retiro' };
const offer = { ...terms, observedOn: '2026-12-01', validThrough: '2026-12-31', expired: false, verification: 'VERIFIED',
  name: 'Molino', amount: 10, evidenceId: 'a' };
const page = (supplierId, offset, average = 11) => ({
  studyId: 'study', total: 2, offset, suppliers: [{ supplierId, quotes: [{ ...offer, evidenceId: supplierId }] }],
  comparisons: [{ terms, count: 2, average }],
});

it('keeps server averages separate from quotes without evidence IDs and rejects drift', async () => {
  const client = { suppliers: vi.fn().mockResolvedValueOnce(page('a', 0)).mockResolvedValueOnce(page('b', 1)) };
  const market = await loadMarket(client, 'study');
  expect(market.quotes.every(q => !('group' in q))).toBe(true);
  expect(market.comparisons).toEqual(page('a', 0).comparisons);
  for (const second of [page('b', 1, 15), page('a', 1), page('b', 0)]) {
    client.suppliers.mockResolvedValueOnce(page('a', 0)).mockResolvedValueOnce(second);
    await expect(loadMarket(client, 'study')).rejects.toThrow();
  }
});

it('keeps distinct terms and excludes conflicting, superseded, expired, unverified or incomplete offers from cost', async () => {
  const changes = [{}, { amount: 18 }, { observedOn: '2026-11-28' }, { minimumQuantity: 3 },
    { coverage: 'Sur' }, { unit: 'g' }, { conditions: null }, { delivery: 'Domicilio' },
    { kind: 'CONFIRMED_QUOTE' }, { input: 'Grano especial' }];
  const quotes = changes.map((change, i) => ({ ...offer, ...change, evidenceId: String(i) }));
  const market = await loadMarket({ suppliers: async () => ({ studyId: 'study', total: 1, offset: 0,
    suppliers: [{ supplierId: 'mill', quotes }], comparisons: [] }) }, 'study');
  expect(market.quotes.slice(0, 3).map(restriction)).toEqual([expect.stringMatching(/contradictorios/),
    expect.stringMatching(/contradictorios/), expect.stringMatching(/reciente/)]);
  expect(market.quotes.slice(3).every(q => cost(q, '2')?.perServing === 20)).toBe(true);
  for (const change of [{ amount: null }, { validThrough: null }, { expired: true }, { verification: 'REVIEW_DUE' },
    { currency: 'EUR' }, { amount: undefined }, ...market.quotes.slice(0, 3)]) {
    expect(cost({ ...offer, ...change }, '1')).toBeNull();
  }
  expect(cost({ ...offer, amount: 0 }, '1').perServing).toBe(0);
});
