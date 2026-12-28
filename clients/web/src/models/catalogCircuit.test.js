import { expect, it, vi } from 'vitest';
import { catalogCircuit } from './catalogCircuit.js';

it('opens after three failures, permits a single probe and resumes on recovery', async () => {
  let time = 1;
  const read = catalogCircuit(() => time);
  const signal = new AbortController().signal;
  const fail = vi.fn(async () => { throw new Error('offline'); });
  for (let i = 0; i < 3; i++) await expect(read(fail, signal)).rejects.toThrow('offline');
  await expect(read(fail, signal)).rejects.toThrow(/catálogo/);
  expect(fail).toHaveBeenCalledTimes(3);
  time += 30000;
  await expect(read(fail, signal)).rejects.toThrow('offline');
  await expect(read(fail, signal)).rejects.toThrow(/catálogo/);
  time += 30000;
  const trial = Promise.withResolvers();
  const attempt = read(() => trial.promise, signal);
  await expect(read(fail, signal)).rejects.toThrow(/catálogo/);
  trial.resolve([]);
  expect(await attempt).toEqual([]);
  expect(await read(async () => 'ok', signal)).toBe('ok');
});

it('ignores user cancellation and late success from before the circuit opened', async () => {
  const read = catalogCircuit(() => 5);
  const signal = new AbortController().signal;
  const fail = async () => { throw new Error('offline'); };
  const slow = Promise.withResolvers();
  const request = read(() => slow.promise, signal);
  for (let i = 0; i < 4; i++) await expect(read(fail, AbortSignal.abort())).rejects.toThrow('offline');
  for (let i = 0; i < 3; i++) await expect(read(fail, signal)).rejects.toThrow('offline');
  slow.resolve([]);
  await request;
  await expect(read(fail, signal)).rejects.toThrow(/catálogo/);
});
