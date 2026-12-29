const invalidOrigin = 'VITE_API_ORIGIN must be an HTTPS origin without credentials, a path, a query or a fragment';

export function resolveNativeAccountEndpoint(value) {
  let origin;
  try {
    origin = new URL(value);
  } catch {
    throw new Error(invalidOrigin);
  }
  if (origin.protocol !== 'https:' || origin.username || origin.password
    || origin.href !== new URL(origin.origin).href) {
    throw new Error(invalidOrigin);
  }
  return new URL('/api/v1/account', origin).href;
}
