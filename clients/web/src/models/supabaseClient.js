import { createClient } from '@supabase/supabase-js';

export function createConfiguredClient(env = import.meta.env) {
  const url = env.VITE_SUPABASE_URL;
  const key = env.VITE_SUPABASE_PUBLISHABLE_KEY;
  if (!url || !key) return null;
  const parsed = new URL(url);
  if (!(parsed.protocol === 'https:' || (parsed.protocol === 'http:' && parsed.hostname === '127.0.0.1'))
      || parsed.username || parsed.password || !key.startsWith('sb_publishable_')) {
    throw new Error('Invalid public authentication configuration');
  }
  return createClient(url, key, {
    auth: { persistSession: false, autoRefreshToken: true, detectSessionInUrl: false },
  });
}
