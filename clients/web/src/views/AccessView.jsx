import { useState } from 'react';
import PropTypes from 'prop-types';
import { lifecycleModelProps } from './modelPropTypes.js';
import { useAuthViewModel } from '../viewmodels/useAuthViewModel.js';
import { useOAuthViewModel } from '../viewmodels/useOAuthViewModel.js';

export function AccessView({ model, oauth }) {
  const { status, account, message, canSignOut, signIn, signOut } = useAuthViewModel(model);
  const providerState = useOAuthViewModel(oauth);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const loading = status === 'loading' || providerState.redirecting;
  async function submit(event) {
    event.preventDefault();
    const submittedPassword = password;
    setPassword('');
    await signIn(email, submittedPassword);
  }
  return <main>
    <header><a className="brand" href="/" aria-label="UIO, inicio">UIO<span>Market Intelligence</span></a>
      <span className="location">Quito, Ecuador</span></header>
    <section className="access" aria-busy={loading}>
      <p className="eyebrow">Tu espacio de investigación</p>
      <h1>{account ? 'Mis estudios' : 'Accede a UIO'}</h1>
      {loading && <p role="status">Comprobando acceso…</p>}
      {message && <p role="alert" className="status">{message}</p>}
      {status === 'authenticated' ? <>
        <p className="description">Tu acceso está confirmado.</p>
        <p>La creación de estudios estará disponible en el siguiente incremento.</p>
        <button type="button" onClick={signOut}>Cerrar sesión</button>
      </> : <>
        <p className="description">Inicia sesión con tu cuenta invitada.</p>
        {oauth && <OAuthAccess state={providerState} disabled={loading} />}
        <form onSubmit={submit}>
          <label htmlFor="email">Correo electrónico</label>
          <input id="email" type="email" autoComplete="username" required value={email}
            onChange={event => setEmail(event.target.value)} disabled={loading} />
          <label htmlFor="password">Contraseña</label>
          <input id="password" type="password" autoComplete="current-password" required value={password}
            onChange={event => setPassword(event.target.value)} disabled={loading} />
          <button type="submit" disabled={loading}>{loading ? 'Comprobando…' : 'Iniciar sesión'}</button>
        </form>
        {canSignOut && !message.includes('cierre remoto') && <button type="button" onClick={signOut} disabled={loading}>Cerrar sesión</button>}
        {message.includes('cierre remoto') && <button type="button" onClick={signOut}>Reintentar cierre remoto</button>}
        <p className="help">Si aún no tienes acceso, solicita una invitación al responsable del piloto.</p>
      </>}
    </section>
    <footer>La evidencia orienta. Tú tomas la decisión.</footer>
  </main>;
}

AccessView.propTypes = {
  model: PropTypes.shape({ ...lifecycleModelProps, signIn: PropTypes.func.isRequired, signOut: PropTypes.func.isRequired }).isRequired,
  oauth: PropTypes.shape({ ...lifecycleModelProps, signIn: PropTypes.func.isRequired }),
};

function OAuthAccess({ state, disabled }) {
  const { providers, redirecting, message, signIn } = state;
  if (!providers.length) return null;
  const names = { google: 'Google', azure: 'Microsoft' };
  return <div className="oauth-access">
    {providers.map(provider => <button className="provider-button" type="button" key={provider}
      disabled={disabled || redirecting} onClick={() => signIn(provider)}>
      Continuar con {names[provider]}
    </button>)}
    {redirecting && <p role="status">Redirigiendo al proveedor…</p>}
    {message && <p role="alert" className="status">{message}</p>}
    <p className="help">O utiliza tu correo y contraseña.</p>
  </div>;
}

OAuthAccess.propTypes = {
  state: PropTypes.shape({
    providers: PropTypes.arrayOf(PropTypes.oneOf(['google', 'azure'])).isRequired,
    redirecting: PropTypes.bool.isRequired,
    message: PropTypes.string.isRequired,
    signIn: PropTypes.func.isRequired,
  }).isRequired,
  disabled: PropTypes.bool.isRequired,
};

export function ConfigurationView() {
  return <main><header><span className="brand">UIO<span>Market Intelligence</span></span></header>
    <section className="access"><p className="eyebrow">Acceso al piloto</p><h1>Acceso pendiente</h1>
      <p className="description" role="status">El acceso todavía no está disponible. Contacta al responsable del piloto.</p>
    </section></main>;
}
