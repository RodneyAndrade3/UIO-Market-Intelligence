import { it, expect, vi, afterEach } from 'vitest';
import { createOAuthStorage } from './oauthStorage.js';
import { createClient } from '@supabase/supabase-js';

const browser = () => {
  const values = new Map();
  return { values, getItem: key => values.get(key) ?? null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) };
};
afterEach(() => vi.unstubAllGlobals());

it('keeps session tokens in document memory while a verifier survives the return trip', () => {
  const tab = browser();
  const first = createOAuthStorage('test-project', tab, () => 1000, 'first-document');
  first.storage.setItem(first.storageKey, 'isolated-access-and-refresh-test-only');
  first.storage.setItem(`${first.storageKey}-code-verifier`, 'isolated-pkce-test-only');
  const next = createOAuthStorage('test-project', tab, () => 2000, 'next-document');
  expect(next.storageKey).not.toBe(first.storageKey);
  expect(next.storage.getItem(next.storageKey)).toBeNull();
  expect(next.storage.getItem(`${next.storageKey}-code-verifier`)).toBe('isolated-pkce-test-only');
  expect([...tab.values.values()].join('')).not.toContain('isolated-access-and-refresh-test-only');
  next.storage.removeItem(`${next.storageKey}-code-verifier`);
  expect(tab.values.size).toBe(0);
});

it('expires PKCE verifiers and fails closed on blocked redirect storage', () => {
  const tab = browser(); let time = 0;
  const adapter = createOAuthStorage('test-project', tab, () => time, 'document');
  adapter.storage.setItem(`${adapter.storageKey}-code-verifier`, 'isolated-verifier-test-only');
  time = 600001;
  expect(adapter.storage.getItem(`${adapter.storageKey}-code-verifier`)).toBeNull();
  expect(tab.values.size).toBe(0);
  const blocked = createOAuthStorage('test-project', null, () => 0, 'blocked-document');
  blocked.storage.setItem(blocked.storageKey, 'memory-session-test-only');
  expect(blocked.storage.getItem(blocked.storageKey)).toBe('memory-session-test-only');
  expect(() => blocked.storage.setItem(`${blocked.storageKey}-code-verifier`, 'isolated-test-only')).toThrow();
});

it('isolates projects and supports the official SDK PKCE flow slots across documents', async () => {
  vi.stubGlobal('BroadcastChannel', undefined);
  const tab = browser();
  const first = createOAuthStorage('test-project', tab);
  const client = createClient('https://project.example.test', 'sb_publishable_test_only', {
    auth: { persistSession: true, autoRefreshToken: false, detectSessionInUrl: false, flowType: 'pkce', ...first },
  });
  const { data, error } = await client.auth.signInWithOAuth({ provider: 'google', options: {
    redirectTo: 'http://localhost:3000/access/callback', skipBrowserRedirect: true,
  } });
  expect(error).toBeNull();
  const authorize = new URL(data.url);
  expect(authorize.searchParams.get('provider')).toBe('google');
  expect(authorize.searchParams.get('code_challenge_method')).toBe('s256');
  expect(authorize.searchParams.get('code_challenge')).toBeTruthy();
  const redirect = new URL(authorize.searchParams.get('redirect_to'));
  // The stable SDK default keeps redirect_to exact and uses the legacy verifier.
  // Flow-id redirects are experimental and deliberately not enabled.
  expect(redirect.href).toBe('http://localhost:3000/access/callback');
  const next = createOAuthStorage('test-project', tab);
  expect(next.storage.getItem(`${next.storageKey}-code-verifier`)).toBeTruthy();
  expect(next.storage.getItem(next.storageKey)).toBeNull();
  const otherProject = createOAuthStorage('other-project', tab);
  expect(otherProject.storage.getItem(`${otherProject.storageKey}-code-verifier`)).toBeNull();
});
