import { useEffect, useSyncExternalStore } from 'react';

const empty = Object.freeze({ providers: [], redirecting: false, message: '' });
const noSubscription = () => () => {};
const emptySnapshot = () => empty;

export function useOAuthViewModel(model) {
  const state = useSyncExternalStore(model?.subscribe ?? noSubscription, model?.getSnapshot ?? emptySnapshot);
  useEffect(() => { if (model) { void model.start(); return () => model.stop(); } }, [model]);
  return { ...state, signIn: model?.signIn, cancel: model?.cancel };
}
