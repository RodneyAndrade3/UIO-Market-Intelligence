import { useEffect, useState, useSyncExternalStore } from 'react';
import PropTypes from 'prop-types';

export function InvitationView({ model }) {
  const { status, message, email } = useSyncExternalStore(model.subscribe, model.getSnapshot);
  const [password, setPassword] = useState('');
  const [confirmation, setConfirmation] = useState('');
  const [validation, setValidation] = useState('');
  useEffect(() => { void model.start(); return () => model.stop(); }, [model]);
  const loading = status === 'loading' || status === 'saving';

  async function submit(event) {
    event.preventDefault();
    if (password !== confirmation) return setValidation('Las contraseñas no coinciden.');
    setValidation('');
    const submitted = password;
    setPassword(''); setConfirmation('');
    await model.savePassword(submitted);
  }

  return <main>
    <header><a className="brand" href="/" aria-label="UIO, inicio">UIO<span>Market Intelligence</span></a></header>
    <section className="access" aria-busy={loading}>
      <p className="eyebrow">Invitación al piloto</p>
      <h1>{status === 'complete' ? 'Contraseña guardada' : 'Activa tu acceso'}</h1>
      {loading && <p role="status">{status === 'saving' ? 'Guardando contraseña…' : 'Verificando invitación…'}</p>}
      {message && <p role={status === 'complete' ? 'status' : 'alert'} className="status">{message}</p>}
      {validation && <p role="alert">{validation}</p>}
      {(status === 'ready' || status === 'saving') && <>
        <p className="description">Define tu contraseña de acceso a UIO para {email}.</p>
        <form onSubmit={submit}>
          <label htmlFor="new-password">Nueva contraseña</label>
          <input id="new-password" type="password" autoComplete="new-password" minLength={12} required
            value={password} onChange={event => setPassword(event.target.value)} disabled={loading} />
          <p className="help">Usa al menos 12 caracteres.</p>
          <label htmlFor="confirm-password">Repite la contraseña</label>
          <input id="confirm-password" type="password" autoComplete="new-password" minLength={12} required
            value={confirmation} onChange={event => setConfirmation(event.target.value)} disabled={loading} />
          <button type="submit" disabled={loading}>{loading ? 'Guardando…' : 'Guardar contraseña'}</button>
        </form>
      </>}
      {(status === 'complete' || status === 'invalid') && <p><a href="/">Ir al acceso</a></p>}
    </section>
    <footer>La evidencia orienta. Tú tomas la decisión.</footer>
  </main>;
}

InvitationView.propTypes = {
  model: PropTypes.shape({
    subscribe: PropTypes.func.isRequired,
    getSnapshot: PropTypes.func.isRequired,
    start: PropTypes.func.isRequired,
    stop: PropTypes.func.isRequired,
    savePassword: PropTypes.func.isRequired,
  }).isRequired,
};
