// Session JWTs stay in this document's memory. Only short-lived PKCE material
// survives the round trip in this tab's sessionStorage; localStorage is unused.
export function createOAuthStorage(namespace, browserStorage, now = Date.now, documentId = crypto.randomUUID()) {
  const memory = new Map();
  const storageKey = `${namespace}-${documentId}`;
  const isVerifier = key => key === `${storageKey}-code-verifier`
    || key === `${storageKey}-flows-code-verifier`
    || (key.startsWith(`${storageKey}-flow-`) && key.endsWith('-code-verifier'));
  const persistedKey = key => `${namespace}-pkce${key.slice(storageKey.length)}`;
  return {
    storageKey,
    storage: {
      getItem(key) {
        if (!isVerifier(key)) return memory.get(key) ?? null;
        try {
          const saved = JSON.parse(browserStorage?.getItem(persistedKey(key)) ?? 'null');
          if (saved && typeof saved.value === 'string' && saved.expiresAt > now()) return saved.value;
          browserStorage?.removeItem(persistedKey(key));
        } catch { /* Missing/blocked storage fails the OAuth exchange closed. */ }
        return null;
      },
      setItem(key, value) {
        if (!isVerifier(key)) { memory.set(key, value); return; }
        if (!browserStorage) throw new Error('OAuth redirect storage unavailable');
        browserStorage.setItem(persistedKey(key), JSON.stringify({ value, expiresAt: now() + 600_000 }));
      },
      removeItem(key) {
        memory.delete(key);
        if (isVerifier(key)) browserStorage?.removeItem(persistedKey(key));
      },
    },
  };
}
