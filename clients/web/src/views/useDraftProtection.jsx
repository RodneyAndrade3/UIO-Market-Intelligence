import { useEffect, useState } from 'react';

// Keep the actual form mounted while confirming a close, place change or replacement.
export function useDraftProtection(close) {
  const [dirty, setDirty] = useState(false);
  const [pending, setPending] = useState(null);
  useEffect(() => {
    if (!dirty) return;
    const warn = event => { event.preventDefault(); event.returnValue = true; };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [dirty]);

  function request(action = close, message = 'Se descartarán los datos de este formulario. ¿Quieres continuar?') {
    if (pending) setPending(null);
    else if (!dirty) action();
    else setPending({ action, message });
  }

  const confirmation = pending && <section className="draft-discard" role="alert">
    <p>{pending.message}</p>
    <button type="button" className="navy" onClick={() => setPending(null)}>Seguir editando</button>
    <button type="button" onClick={() => { setPending(null); setDirty(false); pending.action(); }}>Descartar cambios</button>
  </section>;
  return { markDirty: () => setDirty(true), request, confirmation };
}
