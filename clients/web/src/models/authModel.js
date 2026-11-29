export const messages = Object.freeze({
  invalid: 'No se pudo iniciar sesión. Revisa tus credenciales y tu invitación.',
  expired: 'Tu sesión expiró. Inicia sesión de nuevo.',
  unavailable: 'No se pudo comprobar el acceso. Intenta de nuevo.',
  oauth: 'No se pudo completar el acceso con el proveedor. Intenta de nuevo.',
  rejected: 'No se pudo autorizar el acceso. Revisa tu invitación o inicia sesión de nuevo.',
  signOut: 'Sesión local cerrada. No se pudo confirmar el cierre remoto; vuelve a intentarlo.',
});

// Tokens stay inside the model and travel only in an Authorization header to MS-01.
export function createAuthModel(auth, request = fetch, timers = globalThis, options = {}) {
  let state = { status: 'loading', account: null, message: '' };
  let generation = 0;
  let authOperation = 0;
  let lifecycle = 0;
  let expiryTimer;
  let unsubscribe;
  let stopped = false;
  let signedOut = false;
  let authReady = !options.initialization;
  const listeners = new Set();
  const publish = (next) => { state = next; listeners.forEach(listener => listener()); };
  const clearTimer = () => timers.clearTimeout(expiryTimer);
  const anonymous = (message = '') => {
    clearTimer();
    publish({ status: 'anonymous', account: null, message });
  };

  async function checkSession(session) {
    if (stopped || signedOut) return;
    const current = ++generation;
    clearTimer();
    if (!session) return anonymous();
    if (!session.expires_at || session.expires_at * 1000 <= Date.now()) return anonymous(messages.expired);
    publish({ status: 'loading', account: null, message: '' });
    try {
      const response = await request('/api/v1/account', {
        headers: { Authorization: `Bearer ${session.access_token}` }, cache: 'no-store',
      });
      if (stopped || current !== generation) return;
      if (response.status === 401 || response.status === 403) return anonymous(messages.rejected);
      if (!response.ok) return anonymous(messages.unavailable);
      const account = await response.json();
      if (stopped || current !== generation) return;
      if (session.expires_at * 1000 <= Date.now()) return anonymous(messages.expired);
      publish({ status: 'authenticated', account, message: '' });
      expiryTimer = timers.setTimeout(() => { ++generation; anonymous(messages.expired); },
        session.expires_at * 1000 - Date.now());
    } catch { if (!stopped && current === generation) anonymous(messages.unavailable); }
  }

  return {
    getSnapshot: () => state,
    subscribe: (listener) => { listeners.add(listener); return () => listeners.delete(listener); },
    async start() {
      const life = ++lifecycle;
      stopped = false;
      // Defer work outside Supabase's synchronous callback to avoid auth-lock deadlocks.
      const { data } = auth.onAuthStateChange((event, session) => {
        if (stopped || life !== lifecycle) return;
        if (event === 'SIGNED_OUT') {
          const message = signedOut ? '' : messages.expired;
          signedOut = true;
          ++authOperation; ++generation;
          anonymous(message);
        }
        // Initial/OAuth and password sessions are consumed by their explicit
        // operations below. A late SIGNED_IN from an obsolete operation must
        // not impersonate the current attempt through this notification path.
        else if (event === 'TOKEN_REFRESHED' && authReady) {
          const operation = authOperation;
          timers.setTimeout(() => {
            if (life === lifecycle && operation === authOperation) void checkSession(session);
          }, 0);
        }
      });
      unsubscribe = () => data.subscription.unsubscribe();
      const initial = generation;
      try {
        if (options.initialization) {
          const initialized = await options.initialization;
          if (stopped || life !== lifecycle || initial !== generation) return;
          if (!initialized) return anonymous(messages.oauth);
          authReady = true;
        }
        const { data: sessionData, error } = await auth.getSession();
        if (stopped || life !== lifecycle || initial !== generation) return;
        if (error) anonymous(messages.expired);
        else await checkSession(sessionData.session);
      } catch { if (!stopped && life === lifecycle && initial === generation) anonymous(messages.unavailable); }
    },
    stop() { stopped = true; ++lifecycle; ++authOperation; ++generation; clearTimer(); unsubscribe?.(); },
    async signIn(email, password) {
      const operation = ++authOperation;
      const attempt = ++generation;
      signedOut = false;
      authReady = true;
      clearTimer();
      publish({ status: 'loading', account: null, message: '' });
      try {
        const { data, error } = await auth.signInWithPassword({ email, password });
        if (stopped || signedOut || operation !== authOperation) return;
        if (error || !data.session) {
          if (attempt === generation) anonymous(messages.invalid);
          return;
        }
        await checkSession(data.session);
      } catch { if (!stopped && !signedOut && operation === authOperation) anonymous(messages.unavailable); }
    },
    async signOut() {
      const operation = ++authOperation;
      signedOut = true;
      ++generation;
      anonymous();
      try {
        const { error } = await auth.signOut({ scope: 'local' });
        if (error && operation === authOperation && !stopped) anonymous(messages.signOut);
      } catch { if (operation === authOperation && !stopped) anonymous(messages.signOut); }
    },
  };
}
