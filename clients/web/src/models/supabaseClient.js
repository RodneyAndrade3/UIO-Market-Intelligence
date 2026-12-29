import { createClient } from '@supabase/supabase-js';
import { createOAuthStorage } from './oauthStorage.js';

export function createConfiguredClient(env = import.meta.env) {
  const url = env.VITE_SUPABASE_URL;
  const key = env.VITE_SUPABASE_PUBLISHABLE_KEY;
  if (!url || !key) return null;
  const parsed = new URL(url);
  if (!(parsed.protocol === 'https:' || (parsed.protocol === 'http:' && parsed.hostname === '127.0.0.1'))
      || parsed.username || parsed.password || !key.startsWith('sb_publishable_')) {
    throw new Error('Invalid public authentication configuration');
  }
  let redirectStorage;
  try { redirectStorage = globalThis.sessionStorage; } catch { redirectStorage = null; }
  const { storageKey, storage, attempt } = createOAuthStorage(`uio-${parsed.hostname.replace(/[^a-z0-9-]/gi, '-')}`, redirectStorage);
  const client = createClient(url, key, {
    auth: {
      // Supabase uses the supplied adapter only with persistSession=true.
      // The adapter keeps sessions in memory and persists only PKCE verifiers.
      persistSession: true, storage, storageKey, flowType: 'pkce',
      autoRefreshToken: true, detectSessionInUrl: false,
    },
  });
  return { auth: client.auth, attempt };
}
