import { it, expect, vi } from 'vitest';
vi.mock('@supabase/supabase-js', () => ({ createClient: vi.fn(() => ({ auth: {} })) }));
import { createClient } from '@supabase/supabase-js';
import { createConfiguredClient } from './supabaseClient.js';

it('requires explicit public configuration and keeps sessions in memory', () => {
  expect(createConfiguredClient({})).toBeNull();
  createConfiguredClient({ VITE_SUPABASE_URL: 'https://project.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_test_only' });
  expect(createClient).toHaveBeenCalledWith('https://project.example.test', 'sb_publishable_test_only', {
    auth: { persistSession: false, autoRefreshToken: true, detectSessionInUrl: false },
  });
});
it('rejects secret keys and unencrypted remote providers', () => {
  expect(() => createConfiguredClient({ VITE_SUPABASE_URL: 'https://project.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_secret_test_only' })).toThrow();
  expect(() => createConfiguredClient({ VITE_SUPABASE_URL: 'http://remote.example.test', VITE_SUPABASE_PUBLISHABLE_KEY: 'sb_publishable_test_only' })).toThrow();
});
