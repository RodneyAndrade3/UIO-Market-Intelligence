import { expect, it, vi } from 'vitest';
import { authorized, blank, csvPrices, findMenu, parseMenu, serialize, validated } from './menu.js';

const place = { name: 'Café', id: 'local' };
const menu = { establishmentId: place.id, name: place.name, reference: 'Test', attribution: 'Synthetic', license: 'Test',
  approvalReference: 'Owner', text: 'Latte $2', storage: true, display: true, redistribution: true, revoked: false,
  observedOn: '2025-01-01', validUntil: '2099-01-01T00:00:00Z' };

it('parses decimal commas and cups, excluding headings and ambiguous amounts', () => {
  const rows = parseMenu('CAFÉ\nCapuchino 250 ml ... $ 2,55\nLatte USD 3\nCombo $1.50 $2.50\nAgua 300 ml');
  expect(rows).toHaveLength(2);
  expect(rows[0]).toMatchObject({ product: 'Capuchino', quantity: '250', unit: 'ml', amount: '2.55', taxStatus: 'UNKNOWN' });
  expect(rows[1]).toMatchObject({ product: 'Latte', amount: '3' });
  expect(() => parseMenu('Menú del día\n12')).toThrow();
});

it('never truncates long menus silently', () => {
  expect(() => parseMenu('Latte $2\n'.repeat(51))).toThrow(/50/);
});

it('rejects expired, unapproved or mismatched menus', () => {
  expect(authorized(menu, place)).toBe(true);
  for (const change of [{ validUntil: '2001-01-01T00:00:00Z' }, { validUntil: '2099-02-30T00:00:00Z' }, { observedOn: '2024-02-31' }, { revoked: true },
    { establishmentId: 'elsewhere' }, { name: 'Another' }, { approvalReference: '' }, { display: false },
    { storage: false }, { redistribution: false }]) {
    expect(authorized({ ...menu, ...change }, place)).toBe(false);
  }
});

it('does not fetch when no catalog is configured or when transport is insecure', async () => {
  const signal = new AbortController().signal;
  const fetch = vi.spyOn(globalThis, 'fetch');
  try {
    expect(await findMenu(place, signal, '')).toBe(null);
    await expect(findMenu(place, signal, 'http://example.test/menu')).rejects.toThrow();
    expect(fetch).not.toHaveBeenCalled();
  } finally { fetch.mockRestore(); }
});

it('never chooses a catalog entry when the local has ambiguous authorizations', async () => {
  const fetch = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(Response.json([menu, { ...menu, revoked: true }]))
    .mockResolvedValueOnce(Response.json([{ ...menu, display: false }]));
  const signal = new AbortController().signal;
  try {
    await expect(findMenu(place, signal, 'https://catalog.test/feed')).rejects.toThrow(/varios/);
    expect(await findMenu(place, signal, 'https://catalog.test/feed')).toBeNull();
    for (const [url, options] of fetch.mock.calls) {
      expect(url.href).toBe('https://catalog.test/feed');
      expect(options).toMatchObject({ credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer' });
      expect(options.headers).toBeUndefined();
    }
  } finally { fetch.mockRestore(); }
});

const price = { ...blank(), product: 'Café, especial', amount: '0' };
it('preserves missing amounts separately from explicit zero, validates rows and round-trips quoted CSV', () => {
  const inputs = [price, { ...price, product: 'Otro', amount: '', unknownReason: 'Ilegible' }];
  const rows = validated(inputs, place.id);
  expect(rows.map(r => r.amount)).toEqual([0, null]);
  const csv = serialize(rows);
  expect(validated(csvPrices(csv, place.id), place.id)).toEqual(rows);
  expect(() => csvPrices(csv, 'other')).toThrow(/fila/);
  for (const change of [{ quantity: '0' }, { amount: '-1' }, { amount: '' }, { amount: '3.4.5' },
    { unknownReason: 'Missing' }, { unit: 'lb' }]) {
    expect(() => validated([{ ...price, ...change }], place.id)).toThrow();
  }
});
