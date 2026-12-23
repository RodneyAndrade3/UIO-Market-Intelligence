const invalidLink = 'La invitación no es válida o expiró. Solicita una nueva al responsable del piloto.';

// Support Supabase's default invitation fragment and optional token-hash templates.
// Remove URL credentials before rendering or making any provider request.
export function readInvitation(location = globalThis.location, history = globalThis.history) {
  const url = new URL(location.href);
  const fragment = new URLSearchParams(url.hash.slice(1));
  const implicitInvite = ['/', '/access/invite'].includes(url.pathname) && fragment.get('type') === 'invite';
  const isInvitation = url.pathname === '/access/invite' || implicitInvite;
  let tokenHash = url.pathname === '/access/invite' && url.searchParams.get('type') === 'invite'
    ? url.searchParams.get('token_hash') : null;
  if (tokenHash && !/^[A-Za-z0-9_-]{20,2048}$/.test(tokenHash)) tokenHash = null;
  if (isInvitation || url.searchParams.has('token_hash') || url.hash) {
    history.replaceState(null, '', isInvitation ? '/access/invite' : url.pathname);
  }
  if (implicitInvite && fragment.get('access_token') && fragment.get('refresh_token')) {
    return { session: { access_token: fragment.get('access_token'), refresh_token: fragment.get('refresh_token') } };
  }
  return isInvitation ? { tokenHash } : null;
}

export function createInvitationModel(auth, initialInvitation) {
  let invitation = initialInvitation;
  let state = { status: 'loading', message: '', email: '' };
  let generation = 0;
  let verification;
  const listeners = new Set();
  const publish = next => { state = next; listeners.forEach(listener => listener()); };

  async function verify() {
    const challenge = invitation;
    invitation = null;
    if (!challenge?.tokenHash && !challenge?.session) return null;
    try {
      const result = challenge.tokenHash
        ? await auth.verifyOtp({ token_hash: challenge.tokenHash, type: 'invite' })
        : await auth.setSession(challenge.session);
      if (result.error || !result.data?.session) return null;
      // Always obtain authentic, current identity from the provider, not URL claims.
      const { data, error } = await auth.getUser();
      const user = data?.user;
      return !error && user?.email_confirmed_at && user?.email ? { email: user.email } : null;
    } catch { return null; }
  }

  return {
    getSnapshot: () => state,
    subscribe: listener => { listeners.add(listener); return () => listeners.delete(listener); },
    async start() {
      const current = ++generation;
      // React StrictMode can mount twice; an invitation must be consumed only once.
      verification ??= verify();
      const verified = await verification;
      if (current === generation) publish(verified
        ? { status: 'ready', message: '', email: verified.email } : { status: 'invalid', message: invalidLink, email: '' });
    },
    stop() { ++generation; },
    async savePassword(password) {
      if (state.status !== 'ready') return;
      const current = ++generation;
      const email = state.email;
      publish({ status: 'saving', message: '', email });
      try {
        const { error } = await auth.updateUser({ password });
        if (current !== generation) return;
        if (error) return publish({ status: 'ready', message: 'No se pudo guardar la contraseña. Intenta de nuevo.', email });
        let remoteSignOutFailed = false;
        try { remoteSignOutFailed = Boolean((await auth.signOut({ scope: 'local' })).error); }
        catch { remoteSignOutFailed = true; }
        if (current !== generation) return;
        publish({ status: 'complete', email, message: remoteSignOutFailed
          ? 'Contraseña guardada. El cierre remoto de la sesión de activación no pudo confirmarse.'
          : 'Contraseña guardada. Ya puedes ir al acceso; el responsable del piloto debe habilitar tu cuenta.' });
      } catch {
        if (current === generation) publish({ status: 'ready', message: 'No se pudo guardar la contraseña. Intenta de nuevo.', email });
      }
    },
  };
}
