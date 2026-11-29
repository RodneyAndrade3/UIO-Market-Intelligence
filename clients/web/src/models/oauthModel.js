export const oauthMessage = 'No se pudo completar el acceso con el proveedor. Intenta de nuevo.';
const providersAllowed = Object.freeze(['google', 'azure']);

export function readOAuthCallback(location = globalThis.location, history = globalThis.history) {
  const url = new URL(location.href);
  const authQuery = ['code', 'sb_flow_id', 'error', 'error_description'].some(key => url.searchParams.has(key));
  if (url.pathname !== '/access/callback' && !authQuery) return null;
  const code = url.searchParams.get('code');
  const flowId = url.searchParams.get('sb_flow_id');
  const invalid = !['/', '/access/callback'].includes(url.pathname)
    || url.searchParams.has('error') || Boolean(url.hash)
    || url.searchParams.getAll('code').length !== 1 || !code || code.length > 4096
    || url.searchParams.getAll('sb_flow_id').length > 1
    || (flowId !== null && !/^[A-Za-z0-9_-]{1,128}$/.test(flowId));
  history.replaceState(null, '', '/');
  return invalid ? { error: true } : { code, flowId };
}

export function initializeOAuth(auth, callback) {
  if (!callback) return null;
  if (callback.error) return Promise.resolve(false);
  // Run once outside React effects; cache only success, not the returned tokens.
  return auth.exchangeCodeForSession(callback.code, callback.flowId ? { flowId: callback.flowId } : undefined)
    .then(result => !result.error && Boolean(result.data?.session), () => false);
}

export function createOAuthModel(auth, settings, request = fetch, origin = globalThis.location.origin) {
  let state = { providers: [], redirecting: false, message: '' };
  let lifecycle = 0;
  let configuration;
  const listeners = new Set();
  const publish = next => { state = next; listeners.forEach(listener => listener()); };
  async function discover() {
    try {
      const response = await request(`${settings.url}/auth/v1/settings`, {
        headers: { apikey: settings.key }, cache: 'no-store',
      });
      if (!response.ok) return [];
      const data = await response.json();
      return providersAllowed.filter(provider => data.external?.[provider] === true);
    } catch { return []; }
  }
  return {
    getSnapshot: () => state,
    subscribe: listener => { listeners.add(listener); return () => listeners.delete(listener); },
    async start() {
      const current = ++lifecycle;
      configuration ??= discover();
      const providers = await configuration;
      if (current === lifecycle) publish({ ...state, providers });
    },
    stop() { ++lifecycle; },
    async signIn(provider) {
      if (state.redirecting || !state.providers.includes(provider) || !providersAllowed.includes(provider)) return;
      const current = lifecycle;
      publish({ ...state, redirecting: true, message: '' });
      try {
        const callback = new URL('/access/callback', origin);
        if (!(callback.protocol === 'https:' || (callback.protocol === 'http:'
          && ['localhost', '127.0.0.1'].includes(callback.hostname)))) throw new Error('HTTPS required');
        const options = { redirectTo: callback.href };
        if (provider === 'azure') options.scopes = 'email';
        const { error } = await auth.signInWithOAuth({ provider, options });
        if (error && current === lifecycle) publish({ ...state, redirecting: false, message: oauthMessage });
      } catch {
        if (current === lifecycle) publish({ ...state, redirecting: false, message: oauthMessage });
      }
    },
  };
}
