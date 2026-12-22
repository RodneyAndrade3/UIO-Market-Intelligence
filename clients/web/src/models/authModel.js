import { createStudyClient } from './studyClient.js';

export const messages = Object.freeze({
  invalid: 'No se pudo iniciar sesión. Revisa tus credenciales y tu invitación.',
  expired: 'Tu sesión expiró. Inicia sesión de nuevo.',
  unavailable: 'No se pudo comprobar el acceso. Intenta de nuevo.',
  oauth: 'No se pudo completar el acceso con el proveedor. Intenta de nuevo.',
  rejected: 'No se pudo autorizar el acceso. Intenta iniciar sesión de nuevo.',
  signOut: 'Sesión local cerrada. No se pudo confirmar el cierre remoto; vuelve a intentarlo.',
});

// Tokens stay inside the model and travel only in an Authorization header to MS-01.
export function createAuthModel(auth, request = fetch, timers = globalThis, options = {}) {
  const accountEndpoint = options.accountEndpoint ?? '/api/v1/account';
  const transport = options.accountEndpoint ? { redirect: 'error', credentials: 'omit' } : {};
  let state = { status: 'loading', account: null, message: '', canSignOut: false };
  let studies;
  let generation = 0;
  let authOperation = 0;
  let lifecycle = 0;
  let expiryTimer;
  let unsubscribe;
  let stopped = false;
  let signedOut = false;
  let authReady = !options.initialization;
  let callbackConsumed = false;
  const listeners = new Set();
  const publish = (next) => { state = next; listeners.forEach(listener => listener()); };
  const clearTimer = () => timers.clearTimeout(expiryTimer);
  const anonymous = (message = '', canSignOut = false) => {
    clearTimer();
    studies = undefined;
    publish({ status: 'anonymous', account: null, message, canSignOut });
  };

  const enrollmentEnabled = provider => (provider === 'google' && options.googleEnrollment === true)
    || (provider === 'azure' && options.microsoftEnrollment === true);

  async function checkSession(session, allowEnrollment = false) {
    if (stopped || signedOut) return;
    const current = ++generation;
    clearTimer();
    if (!session) return anonymous(options.emailNotice || '');
    if (!session.expires_at || session.expires_at * 1000 <= Date.now()) return anonymous(messages.expired, true);
    publish({ status: 'loading', account: null, message: '', canSignOut: true });
    try {
      const config = {
        ...transport,
        headers: { Authorization: `Bearer ${session.access_token}` }, cache: 'no-store',
      };
      let response = await request(accountEndpoint, config);
      if (stopped || current !== generation) return;
      // MS-01 returns 401 when the signed user has no approved account yet.
      // MS-01 independently verifies provider, subject and account eligibility.
      if (response.status === 401 && allowEnrollment) {
        const result = await request(accountEndpoint + '/enrollment', {
          ...config, method: 'POST', credentials: 'omit', redirect: 'error',
        });
        if (stopped || current !== generation) return;
        if (result.status !== 204) {
          return anonymous([401, 403].includes(result.status) ? messages.rejected : messages.unavailable, true);
        }
        response = await request(accountEndpoint, config);
        if (stopped || current !== generation) return;
      }
      if (response.status === 401 || response.status === 403) return anonymous(messages.rejected, true);
      if (!response.ok) return anonymous(messages.unavailable, true);
      const account = await response.json();
      if (stopped || current !== generation) return;
      if (session.expires_at * 1000 <= Date.now()) return anonymous(messages.expired, true);
      studies = createStudyClient(request, accountEndpoint, session,
        () => !stopped && generation === current && state.status === 'authenticated'
          && session.expires_at * 1000 > Date.now(),
        () => { ++generation; anonymous(messages.expired, true); });
      publish({ status: 'authenticated', account, message: '', canSignOut: true });
      expiryTimer = timers.setTimeout(() => { ++generation; anonymous(messages.expired, true); },
        session.expires_at * 1000 - Date.now());
    } catch { if (!stopped && current === generation) anonymous(messages.unavailable, true); }
  }

  return {
    get studies() { return state.status === 'authenticated' ? studies : undefined; },
    getSnapshot: () => state,
    subscribe: (listener) => { listeners.add(listener); return () => listeners.delete(listener); },
    async start() {
      const life = ++lifecycle;
      stopped = false;
      // Defer work outside Supabase's synchronous callback to avoid auth-lock deadlocks.
      const { data } = auth.onAuthStateChange((event, session) => {
        if (stopped || life !== lifecycle) return;
        if (event === 'SIGNED_OUT') {
          options.nativeFlow?.cancel();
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
        let socialSubject;
        if (options.initialization) {
          const initialized = await options.initialization;
          if (stopped || life !== lifecycle || initial !== generation) return;
          if (!initialized) return anonymous(messages.oauth);
          if (!callbackConsumed && enrollmentEnabled(initialized.provider)) {
            socialSubject = initialized.subject;
          }
          callbackConsumed = true;
          authReady = true;
        }
        const { data: sessionData, error } = await auth.getSession();
        if (stopped || life !== lifecycle || initial !== generation) return;
        const socialLogin = Boolean(socialSubject) && socialSubject === sessionData?.session?.user?.id;
        if (error) anonymous(messages.expired);
        else await checkSession(sessionData.session, socialLogin);
      } catch { if (!stopped && life === lifecycle && initial === generation) anonymous(messages.unavailable); }
    },
    stop() {
      stopped = true; ++lifecycle; ++authOperation; ++generation;
      options.nativeFlow?.cancel(); clearTimer(); unsubscribe?.();
    },
    async signInNative(provider) {
      if (!options.nativeFlow || stopped || state.canSignOut || state.status !== 'anonymous') return;
      const operation = ++authOperation;
      ++generation;
      signedOut = false;
      authReady = false;
      try {
        const session = await options.nativeFlow.exchange(provider);
        if (stopped || signedOut || operation !== authOperation) return;
        await checkSession(session, enrollmentEnabled(provider));
      } catch {
        if (!stopped && operation === authOperation) {
          signedOut = true;
          anonymous(messages.oauth);
        }
      } finally {
        if (operation === authOperation) authReady = true;
      }
    },
    async signIn(email, password) {
      const previousSession = state.canSignOut;
      const operation = ++authOperation;
      const attempt = ++generation;
      signedOut = false;
      authReady = true;
      clearTimer();
      publish({ status: 'loading', account: null, message: '', canSignOut: previousSession });
      try {
        const { data, error } = await auth.signInWithPassword({ email, password });
        if (stopped || signedOut || operation !== authOperation) return;
        if (error || !data.session) {
          if (attempt === generation) anonymous(options.emailEnrollment
            ? 'Revisa tus credenciales y confirma tu correo antes de ingresar.' : messages.invalid, previousSession);
          return;
        }
        await checkSession(data.session, options.emailEnrollment === true);
      } catch { if (!stopped && !signedOut && operation === authOperation) anonymous(messages.unavailable, previousSession); }
    },
    async signOut() {
      options.nativeFlow?.cancel();
      const operation = ++authOperation;
      signedOut = true;
      ++generation;
      anonymous();
      try {
        const { error } = await auth.signOut({ scope: 'local' });
        if (error && operation === authOperation && !stopped) anonymous(messages.signOut, true);
      } catch { if (operation === authOperation && !stopped) anonymous(messages.signOut, true); }
    },
  };
}
