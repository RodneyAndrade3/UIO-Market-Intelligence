const ttl = 300_000;
const failure = () => new Error('Native authorization unavailable');

function httpsOrigin(value) {
  const url = new URL(value);
  if (url.protocol !== 'https:' || url.href !== url.origin + '/') throw failure();
  return url.origin;
}

// Return the fixed bridge for the bundled client. Never fall back to WebView OAuth.
export function nativeBridge(env, host = globalThis) {
  if (env.VITE_NATIVE_OAUTH !== 'true') return null;
  try {
    const issuer = httpsOrigin(env.VITE_SUPABASE_URL);
    const capacitor = host.Capacitor;
    if (host.location.origin === 'https://localhost' && typeof capacitor?.nativePromise === 'function') {
      return {
        issuer, callback: httpsOrigin(env.VITE_NATIVE_AUTH_ORIGIN) + '/access/android',
        available: async () => (await capacitor.nativePromise('UIOOAuth', 'available', {}))?.available === true,
        open: args => capacitor.nativePromise('UIOOAuth', 'open', args),
        cancel: () => capacitor.nativePromise('UIOOAuth', 'cancel', {}),
      };
    }
    const invoke = host.__TAURI__?.core?.invoke;
    if (host.location.origin === 'https://tauri.localhost' && typeof invoke === 'function') {
      return {
        issuer, callback: 'http://127.0.0.1:43821/access/windows',
        open: args => invoke('oauth_open', args),
        cancel: () => invoke('oauth_cancel'),
      };
    }
  } catch { /* Keep email access available for an unconfigured shell. */ }
  return null;
}

function validateAuthorization(address, issuer, provider, redirect) {
  const url = new URL(address);
  const params = url.searchParams;
  const expected = ['provider', 'redirect_to', 'code_challenge', 'code_challenge_method'];
  if (provider === 'azure') expected.push('scopes');
  if (url.origin !== issuer || url.pathname !== '/auth/v1/authorize' || url.username || url.password || url.hash
      || [...params].length !== expected.length || expected.some(key => params.getAll(key).length !== 1)
      || params.get('provider') !== provider || params.get('redirect_to') !== redirect
      || params.get('code_challenge_method')?.toLowerCase() !== 's256'
      || !/^[a-zA-Z0-9_-]{43}$/.test(params.get('code_challenge'))
      || (provider === 'azure' && params.get('scopes') !== 'email')) throw failure();
}

function readCode(address, callback, state) {
  if (typeof address !== 'string' || !address.startsWith(callback + '?') || address.includes('#')) throw failure();
  const { searchParams } = new URL(address);
  const code = searchParams.get('code');
  if ([...searchParams].length !== 2 || searchParams.get('state') !== state
      || !code || code.length > 4096 || !/^[A-Za-z0-9._~-]+$/.test(code)) throw failure();
  return code;
}

export function createNativeFlow(auth, bridge) {
  let pending;
  function cancel() {
    const attempt = pending;
    if (!attempt) return;
    if (attempt.redeeming) {
      attempt.cancelled = true;
      return;
    }
    pending = null;
    attempt.reject(failure());
    if (attempt.opened) void Promise.resolve().then(() => bridge.cancel()).catch(() => {});
  }
  return {
    cancel,
    async exchange(provider) {
      if (pending || !['google', 'azure'].includes(provider)) throw failure();
      const bytes = crypto.getRandomValues(new Uint8Array(32));
      const state = Array.from(bytes, byte => byte.toString(16).padStart(2, '0')).join('');
      const redirectTo = bridge.callback + '?state=' + state;
      const attempt = { expires: Date.now() + ttl };
      const interrupted = new Promise((_, reject) => { attempt.reject = reject; });
      pending = attempt;
      const timeout = setTimeout(cancel, ttl);
      try {
        const options = { redirectTo, skipBrowserRedirect: true };
        if (provider === 'azure') options.scopes = 'email';
        const start = await Promise.race([auth.signInWithOAuth({ provider, options }), interrupted]);
        if (pending !== attempt || start.error || !start.data?.flowId || Date.now() >= attempt.expires) throw failure();
        const { url, flowId } = start.data;
        validateAuthorization(url, bridge.issuer, provider, redirectTo);
        attempt.opened = true;
        const result = await Promise.race([bridge.open({ url, state }), interrupted]);
        if (pending !== attempt || Date.now() >= attempt.expires) throw failure();
        const code = readCode(result?.callbackUrl, bridge.callback, state);
        // Consume the attempt before yielding. Only the SDK's original PKCE slot can redeem it.
        attempt.redeeming = true;
        const exchange = await auth.exchangeCodeForSession(code, { flowId });
        const session = exchange.data?.session;
        if (exchange.error || !session?.user?.id || !session.access_token) throw failure();
        if (attempt.cancelled || Date.now() >= attempt.expires) {
          await auth.signOut({ scope: 'local' });
          throw failure();
        }
        return session;
      } finally {
        if (pending === attempt) pending = null;
        clearTimeout(timeout);
      }
    },
  };
}
