import { afterEach, expect, it, vi } from 'vitest';
import { displayPoint, findAddresses, initialPoint, inQuito, pointFromText } from './location.js';

afterEach(() => vi.unstubAllGlobals());

it('accepts WGS84 input in latitude, longitude order inside the Quito envelope', () => {
  expect(displayPoint(pointFromText(' -0.183873, -78.484703 '))).toBe(displayPoint(initialPoint));
  expect(inQuito({ latitude: 0, longitude: -78.5 })).toBe(true);
  expect(inQuito(pointFromText('-78.4, -0.1'))).toBe(false);
  expect(inQuito({ latitude: NaN, longitude: -78.5 })).toBe(false);
  expect(pointFromText('La Carolina')).toBeNull();
});

it('restricts address results to Quito, deduplicates and reverses GeoJSON axis order', async () => {
  const feature = (coordinates, countrycode) => ({ geometry: { type: 'Point', coordinates },
    properties: { countrycode, name: 'Parque', city: 'Quito' } });
  const here = feature([-78.48, -0.18], 'EC');
  const fetch = vi.fn(async () => ({ ok: true, json: async () => ({ features: [
    here, here, feature([-79.9, -2.1], 'EC'), feature([-78.45, -0.17], 'CO'),
  ] }) }));
  vi.stubGlobal('fetch', fetch);
  const signal = new AbortController().signal;
  const rows = await findAddresses('Parque & Quito', signal);
  expect(rows).toEqual([{ latitude: -0.18, longitude: -78.48, label: 'Parque, Quito' }]);
  const [url, options] = fetch.mock.calls[0];
  expect(url.searchParams.get('q')).toBe('Parque & Quito');
  expect(url.searchParams.get('bbox')).toBe('-78.7,-0.5,-78.3,0.1');
  expect(options).toEqual({ credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer', signal });
});

it('does not return a fabricated address when the provider fails', async () => {
  vi.stubGlobal('fetch', async () => ({ ok: false }));
  await expect(findAddresses('Quito')).rejects.toThrow('Search unavailable');
});
