// Supabase validates the email link. A new password login is required on all
// clients, including when the link is opened in a different tab or on a phone.
const path = '/access/confirmed';

export function readEmailReturn(location = globalThis.location, history = globalThis.history) {
  const url = new URL(location.href);
  if (url.pathname !== path) return '';
  history.replaceState(null, '', '/');
  const codes = url.searchParams.getAll('code');
  if (url.hash || url.searchParams.has('error') || url.searchParams.has('error_code')
      || codes.length !== 1 || !codes[0] || codes[0].length > 4096) {
    return 'El enlace no es válido o ya se usó. Intenta iniciar sesión si ya confirmaste tu correo.';
  }
  // Treat even a well-formed return as untrusted. Never exchange it for access.
  return 'Si confirmaste tu correo, inicia sesión con tu contraseña en la web o en la aplicación.';
}

export function emailCallback(env, native, origin = globalThis.location.origin) {
  if (env.VITE_EMAIL_REGISTRATION !== 'true') return null;
  try {
    const web = new URL(native ? env.VITE_REGISTRATION_WEB_ORIGIN : origin);
    const local = !native && web.protocol === 'http:' && ['localhost', '127.0.0.1'].includes(web.hostname);
    if ((!local && web.protocol !== 'https:') || web.href !== web.origin + '/') return null;
    return new URL(path, web).href;
  } catch { return null; }
}

export function createRegistration(auth, callback) {
  if (!callback) return undefined;
  return async (email, password) => {
    try {
      const { data, error } = await auth.signUp({
        email: email.trim(), password, options: { emailRedirectTo: callback },
      });
      if (data?.session) {
        // Refuse a configuration that issues a live session at signup.
        await auth.signOut({ scope: 'local' });
        return false;
      }
      return !error || ['user_already_exists', 'email_exists'].includes(error.code);
    } catch { return false; }
  };
}
