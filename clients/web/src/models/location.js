export const quito = { south: -0.5, west: -78.7, north: 0.1, east: -78.3 };
export const initialPoint = { latitude: -0.183873, longitude: -78.484703, label: 'Parque La Carolina, Quito' };

export function inQuito({ latitude, longitude }) {
  return Number.isFinite(latitude) && Number.isFinite(longitude)
    && latitude >= quito.south && latitude <= quito.north && longitude >= quito.west && longitude <= quito.east;
}

export function pointFromText(text) {
  const pair = text.trim().match(/^(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?)$/);
  return pair ? { latitude: Number(pair[1]), longitude: Number(pair[2]) } : null;
}

export function displayPoint(point) {
  return point.latitude.toFixed(6) + ', ' + point.longitude.toFixed(6);
}

export async function findAddresses(query, signal) {
  const url = new URL('https://photon.komoot.io/api/');
  url.searchParams.set('q', query);
  url.searchParams.set('bbox', [quito.west, quito.south, quito.east, quito.north].join(','));
  url.searchParams.set('limit', '6');
  const response = await fetch(url, { signal, credentials: 'omit', redirect: 'error', referrerPolicy: 'no-referrer' });
  if (!response.ok) throw new Error('Search unavailable');
  const data = await response.json();
  const points = [];
  for (const item of data.features) {
    if (item.geometry?.type !== 'Point') continue;
    const [longitude, latitude] = item.geometry.coordinates;
    const p = item.properties;
    if (!inQuito({ latitude, longitude }) || p?.countrycode !== 'EC') continue;
    const street = [p.street, p.housenumber].filter(Boolean).join(' ');
    const label = [...new Set([p.name, street, p.district, p.city].filter(Boolean))].join(', ');
    if (label && !points.some(point => point.latitude === latitude && point.longitude === longitude)) {
      points.push({ label, latitude, longitude });
    }
  }
  return points;
}
