// Session JWTs stay in this document's memory. Only short-lived PKCE material
// survives the round trip in this tab's sessionStorage; localStorage is unused.
export function createOAuthStorage(namespace, browserStorage, now = Date.now, documentId = crypto.randomUUID()) {
  const memory = new Map();
  const storageKey = `${namespace}-${documentId}`;
  const isVerifier = key => key === `${storageKey}-code-verifier`
    || key === `${storageKey}-flows-code-verifier`
    || (key.startsWith(`${storageKey}-flow-`) && key.endsWith('-code-verifier'));
  const persistedKey = key => `${namespace}-pkce${key.slice(storageKey.length)}`;
  const verifierKey = `${storageKey}-code-verifier`;
  let nextProvider;
  // Attach the clicked provider to this tab's exact SDK verifier. New email
  // verifiers overwrite the marker. Neither the URL nor user metadata supplies it.
  const attempt = {
    begin(provider) { nextProvider = provider; },
    consume() {
      nextProvider = undefined;
      try {
        const key = persistedKey(verifierKey);
        const saved = JSON.parse(browserStorage?.getItem(key) ?? 'null');
        if (!saved?.provider) return null;
        const { value, expiresAt, provider } = saved;
        // The SDK still needs the verifier for exchange, including invited users.
        browserStorage.setItem(key, JSON.stringify({ value, expiresAt }));
        if (typeof value === 'string' && value && expiresAt > now() && expiresAt <= now() + 600_000
            && ['google', 'azure'].includes(provider)) return provider;
      } catch { /* No enrollment when storage is unavailable. */ }
      return null;
    },
  };
  return {
    attempt,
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
        const provider = key === verifierKey ? nextProvider : undefined;
        if (key === verifierKey) nextProvider = undefined;
        browserStorage.setItem(persistedKey(key), JSON.stringify({ value, expiresAt: now() + 600_000, provider }));
      },
      removeItem(key) {
        memory.delete(key);
        if (isVerifier(key)) browserStorage?.removeItem(persistedKey(key));
      },
    },
  };
}
