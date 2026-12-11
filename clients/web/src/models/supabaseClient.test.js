import { it, expect, vi } from 'vitest';
vi.mock('@supabase/supabase-js', () => ({ createClient: vi.fn(() => ({ auth: {} })) }));
import { createClient } from '@supabase/supabase-js';
import { createConfiguredClient } from './supabaseClient.js';

it('requires explicit public configuration and keeps sessions in memory', () => {
  expect(createConfiguredClient({})).toBeNull();
  createConfiguredClient({ VITE_SUPABASE_URL: 'https://project.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_test_only' });
  expect(createClient).toHaveBeenCalledWith('https://project.example.test', 'sb_publishable_test_only', expect.objectContaining({
    auth: expect.objectContaining({ persistSession: true, flowType: 'pkce', autoRefreshToken: true, detectSessionInUrl: false }),
  }));
  const { auth } = createClient.mock.calls.at(-1)[2];
  const session = JSON.stringify({ access_token: 'isolated-session-test-only' });
  auth.storage.setItem(auth.storageKey, session);
  expect(auth.storage.getItem(auth.storageKey)).toBe(session);
  expect(Object.values(sessionStorage).join('')).not.toContain('isolated-session-test-only');
  createConfiguredClient({ VITE_SUPABASE_URL: 'https://project.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_test_only' });
  const next = createClient.mock.calls.at(-1)[2].auth;
  expect(next.storageKey).not.toBe(auth.storageKey);
  expect(next.storage.getItem(next.storageKey)).toBeNull();
});
it('rejects secret keys and unencrypted remote providers', () => {
  expect(() => createConfiguredClient({ VITE_SUPABASE_URL: 'https://project.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_secret_test_only' })).toThrow();
  expect(() => createConfiguredClient({ VITE_SUPABASE_URL: 'http://remote.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_test_only' })).toThrow();
});
