import { useEffect, useSyncExternalStore } from 'react';

export function useAuthViewModel(model) {
  const state = useSyncExternalStore(model.subscribe, model.getSnapshot);
  useEffect(() => { void model.start(); return () => model.stop(); }, [model]);
  return { ...state, signIn: model.signIn, signOut: model.signOut };
}
