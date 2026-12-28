import { expect, it, vi } from 'vitest';
import { androidPdf } from './androidPdf.js';

const pdf = new Blob(['%PDF-', new Uint8Array(49152)], { type: 'application/pdf' });
const app = nativePromise => ({
  location: { origin: 'https://localhost' },
  Capacitor: { getPlatform: () => 'android', nativePromise },
});

it('leaves browser, desktop and remote pages outside the Android bridge', async () => {
  const send = vi.fn();
  const remote = { ...app(send), location: { origin: 'https://elsewhere.test' } };
  for (const host of [remote, {}, { ...app(send), Capacitor: { getPlatform: () => 'web', nativePromise: send } }]) {
    expect(await androidPdf(pdf, host)).toBeNull();
  }
  expect(send).not.toHaveBeenCalled();
});

it('sends bounded sequential blocks and never passes a destination to the picker', async () => {
  const send = vi.fn(async () => ({ saved: true }));
  expect(await androidPdf(pdf, app(send))).toBe(true);
  const calls = send.mock.calls;
  expect(calls.map(([plugin, method]) => plugin + '.' + method))
    .toEqual(['UIOReport.begin', 'UIOReport.append', 'UIOReport.append', 'UIOReport.save']);
  expect(calls[0][2]).toEqual({ size: pdf.size });
  expect(calls[1][2].offset).toBe(0);
  expect(calls[1][2].data).toHaveLength(65536);
  expect(atob(calls[1][2].data).slice(0, 5)).toBe('%PDF-');
  expect(calls[2][2].offset).toBe(49152);
  expect(atob(calls[2][2].data)).toHaveLength(5);
  expect(calls[3][2]).toEqual({});
});

it('distinguishes picker cancellation from a successful save', async () => {
  expect(await androidPdf(pdf, app(async () => ({ cancelled: true })))).toBe(false);
});

it('discards a partial transfer on failure without opening a second download path', async () => {
  const send = vi.fn(async (_, method) => { if (method === 'append') throw new Error('interrupted'); });
  await expect(androidPdf(pdf, app(send))).rejects.toThrow('interrupted');
  expect(send.mock.calls.map(call => call[1])).toEqual(['begin', 'append', 'cancel']);
});

it('rejects invalid sizes and types before allocating a native buffer', async () => {
  const send = vi.fn();
  for (const invalid of [{ type: 'application/pdf', size: 20000001 }, new Blob(['%PDF-'])]) {
    await expect(androidPdf(invalid, app(send))).rejects.toThrow();
  }
  expect(send).not.toHaveBeenCalled();
});
