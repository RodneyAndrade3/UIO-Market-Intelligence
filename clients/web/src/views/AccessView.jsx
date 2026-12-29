import { useRef, useState } from 'react';
import PropTypes from 'prop-types';
import googleMark from '../assets/google-mark.png';
import microsoftMark from '../assets/microsoft-mark.png';
import panecillo from '../assets/panecillo.png';
import uioLogo from '../assets/uio-logo.png';
import { lifecycleModelProps } from './modelPropTypes.js';
import { useAuthViewModel } from '../viewmodels/useAuthViewModel.js';
import { useOAuthViewModel } from '../viewmodels/useOAuthViewModel.js';
import './sign-in.css';

const providers = {
  google: { name: 'Google', mark: googleMark },
  azure: { name: 'Microsoft', mark: microsoftMark },
};

export function AccessView({ model, oauth, registrationEnabled = false, register }) {
  const { status, message, canSignOut, signIn, signOut } = useAuthViewModel(model);
  const providerState = useOAuthViewModel(oauth);

  // The model clears its account immediately, before the provider finishes signing out.
  const [closing, setClosing] = useState(false);
  async function closeSession() {
    setClosing(true);
    try { await signOut(); } finally { setClosing(false); }
  }

  if (status === 'authenticated') {
    return <main>
      <header><a className="brand" href="/" aria-label="UIO, inicio">UIO<span>Market Intelligence</span></a>
        <span className="location">Quito, Ecuador</span></header>
      <section className="access">
        <p className="eyebrow">Tu espacio de investigación</p>
        <h1>Mis estudios</h1>
        <p className="description">Tu acceso está confirmado.</p>
        <p>La creación de estudios estará disponible en el siguiente incremento.</p>
        <button type="button" onClick={closeSession}>Cerrar sesión</button>
      </section>
      <footer>La evidencia orienta. Tú tomas la decisión.</footer>
    </main>;
  }

  return <main className="sign-in">
    <a className="sign-in__brand" href="/">
      <img src={uioLogo} alt="UIO Market Intelligence" />
      <img className="sign-in__brand-lettering" src={uioLogo} alt="" />
    </a>
    {registrationEnabled && (closing || (canSignOut && status === 'anonymous')) ? (
      <section className="sign-in__content" aria-labelledby="session-title">
        <h1 id="session-title">Sesión pendiente</h1>
        {message && <p className="sign-in__feedback sign-in__feedback--error" role="alert">{message}</p>}
        <p className="sign-in__description">Cierra la sesión anterior antes de ingresar o crear una cuenta.</p>
        <button className="sign-in__submit" type="button" onClick={closeSession} disabled={closing}>
          {closing ? 'Cerrando sesión…' : message.includes('cierre remoto') ? 'Reintentar cierre remoto' : 'Cerrar sesión'}
        </button>
      </section>
    ) : (
      <SignInForm checking={status === 'loading'} message={message} canSignOut={canSignOut}
        signIn={signIn} signOut={signOut} providerState={providerState}
        register={registrationEnabled ? register : undefined} />
    )}
    <img className="sign-in__artwork" src={panecillo} alt="" />
  </main>;
}

AccessView.propTypes = {
  registrationEnabled: PropTypes.bool,
  register: PropTypes.func,
  model: PropTypes.shape({ ...lifecycleModelProps, signIn: PropTypes.func.isRequired, signOut: PropTypes.func.isRequired }).isRequired,
  oauth: PropTypes.shape({ ...lifecycleModelProps, signIn: PropTypes.func.isRequired }),
};

function SignInForm({ checking, message, canSignOut, signIn, signOut, providerState, register }) {
  const [mode, setMode] = useState('login');
  const [confirmation, setConfirmation] = useState('');
  const [registrationError, setRegistrationError] = useState('');
  const emailInput = useRef(null);
  const confirmationInput = useRef(null);
  const registering = mode === 'register' && Boolean(register);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const loading = checking || submitting || providerState.redirecting;
  const remoteSignOutFailed = message.includes('cierre remoto');

  const progress = registering ? 'Creando cuenta…' : 'Iniciando sesión…';
  const mismatch = registering && registrationError && password !== confirmation;

  function clearPassword() {
    setPassword('');
    setConfirmation('');
    setShowPassword(false);
  }

  function switchMode(nextMode) {
    clearPassword();
    setRegistrationError('');
    setMode(nextMode);
    emailInput.current?.focus();
  }

  async function submit(event) {
    event.preventDefault();
    if (loading) return;
    if (registering && password !== confirmation) {
      setRegistrationError('Las contraseñas no coinciden.');
      confirmationInput.current.focus();
      return;
    }
    const submittedPassword = password;
    clearPassword();
    setRegistrationError('');
    setSubmitting(true);
    try {
      if (registering) {
        const accepted = await register(email, submittedPassword).catch(() => false);
        if (accepted) setMode('pending');
        else setRegistrationError('No se pudo completar la solicitud. Inténtalo de nuevo.');
      } else {
        await signIn(email, submittedPassword);
      }
    } finally {
      setSubmitting(false);
    }
  }

  if (register && mode === 'pending') {
    return <section className="sign-in__content" aria-labelledby="sign-in-title">
      <h1 id="sign-in-title">Revisa tu correo</h1>
      <p className="sign-in__description" role="status">
        Si recibes un enlace de confirmación, ábrelo antes de iniciar sesión. Revisa también la carpeta de spam.
      </p>
      <button className="sign-in__secondary" type="button" onClick={() => switchMode('login')}>
        Volver al inicio de sesión
      </button>
    </section>;
  }

  return <section className="sign-in__content" aria-labelledby="sign-in-title">
    <h1 id="sign-in-title">{registering ? 'Crea tu cuenta' : 'Inicia sesión'}</h1>
    <p className="sign-in__description">
      {registering ? 'Usa tu correo electrónico para registrarte.' :
        register ? 'Accede a tus estudios de mercado.' : 'Accede con tu cuenta invitada.'}
    </p>
    {checking && !submitting && <p className="sign-in__feedback" role="status">Comprobando acceso…</p>}
    {!registering && message && <p className="sign-in__feedback sign-in__feedback--error" role="alert">{message}</p>}
    <form className="sign-in__form" onSubmit={submit} aria-busy={loading}>
      <div className="sign-in__group">
        <label htmlFor="email">Correo electrónico</label>
        <div className="sign-in__field">
          <span className="sign-in__mail" aria-hidden="true" />
          <input ref={emailInput} id="email" name="email" type="email" autoComplete="username" required value={email}
            onChange={event => setEmail(event.target.value)} disabled={loading} />
        </div>
      </div>
      <div className="sign-in__group">
        <label htmlFor="password">Contraseña</label>
        <div className="sign-in__field">
          <input id="password" name="password" type={showPassword ? 'text' : 'password'}
            autoComplete={registering ? 'new-password' : 'current-password'} required value={password}
            onChange={event => { setPassword(event.target.value); setRegistrationError(''); }} disabled={loading} />
          <button className="sign-in__toggle" type="button" aria-controls="password"
            aria-label={showPassword ? 'Ocultar contraseña' : 'Mostrar contraseña'}
            onClick={() => setShowPassword(visible => !visible)} disabled={loading}>
            <span className="sign-in__eye" aria-hidden="true" />
          </button>
        </div>
      </div>
      {registering && <div className="sign-in__group">
        <label htmlFor="confirmation">Repite la contraseña</label>
        <div className="sign-in__field">
          <input ref={confirmationInput} id="confirmation" name="confirmation" type="password"
            autoComplete="new-password" required value={confirmation} disabled={loading}
            aria-invalid={Boolean(mismatch)} aria-describedby={mismatch ? 'registration-error' : undefined}
            onChange={event => { setConfirmation(event.target.value); setRegistrationError(''); }} />
        </div>
        {registrationError && <p id="registration-error" role="alert" className="sign-in__feedback sign-in__feedback--error">
          {registrationError}
        </p>}
      </div>}
      <button className="sign-in__submit" type="submit" disabled={loading}>
        {submitting && <span className="sign-in__spinner" aria-hidden="true" />}
        {submitting ? progress : checking ? 'Comprobando…' : registering ? 'Crear cuenta' : 'Iniciar sesión'}
      </button>
    </form>
    <span className="sign-in__sr-only" role="status">{submitting ? progress : ''}</span>
    {!registering && <OAuthAccess state={providerState} disabled={loading || canSignOut} />}
    {canSignOut && <button className="sign-in__secondary" type="button" onClick={signOut} disabled={loading}>
      {remoteSignOutFailed ? 'Reintentar cierre remoto' : 'Cerrar sesión'}
    </button>}
    {register ? !canSignOut && <p className="sign-in__help">
      {registering ? '¿Ya tienes cuenta?' : '¿Aún no tienes cuenta?'}{' '}
      <button className="sign-in__switch" type="button" disabled={loading}
        onClick={() => switchMode(registering ? 'login' : 'register')}>
        {registering ? 'Iniciar sesión' : 'Crear cuenta'}
      </button>
    </p> : <p className="sign-in__help">Solicita una invitación si aún no tienes acceso.</p>}
  </section>;
}

const providerStateProps = PropTypes.shape({
  providers: PropTypes.arrayOf(PropTypes.oneOf(['google', 'azure'])).isRequired,
  redirecting: PropTypes.bool.isRequired,
  message: PropTypes.string.isRequired,
  signIn: PropTypes.func,
  cancel: PropTypes.func,
});

SignInForm.propTypes = {
  register: PropTypes.func,
  checking: PropTypes.bool.isRequired,
  message: PropTypes.string.isRequired,
  canSignOut: PropTypes.bool.isRequired,
  signIn: PropTypes.func.isRequired,
  signOut: PropTypes.func.isRequired,
  providerState: providerStateProps.isRequired,
};

function OAuthAccess({ state, disabled }) {
  const { providers: enabled, redirecting, message, signIn, cancel } = state;
  if (!enabled.length) return null;
  return <div className="sign-in__oauth">
    <p className="sign-in__divider">o continúa con</p>
    <div className="sign-in__providers">
      {enabled.map(provider => {
        const { name, mark } = providers[provider];
        return <button className="sign-in__secondary" type="button" key={provider}
          aria-label={`Continuar con ${name}`} disabled={disabled} onClick={() => signIn(provider)}>
          <img src={mark} width="20" height="20" alt="" /> {name}
        </button>;
      })}
    </div>
    {redirecting && <p role="status" className="sign-in__feedback">
      {cancel ? 'Completa el acceso en tu navegador.' : 'Redirigiendo al proveedor…'}
    </p>}
    {redirecting && cancel && <button type="button" className="sign-in__switch" onClick={cancel}>
      Cancelar acceso
    </button>}
    {message && <p role="alert" className="sign-in__feedback sign-in__feedback--error">{message}</p>}
  </div>;
}

OAuthAccess.propTypes = { state: providerStateProps.isRequired, disabled: PropTypes.bool.isRequired };

export function ConfigurationView() {
  return <main><header><span className="brand">UIO<span>Market Intelligence</span></span></header>
    <section className="access"><p className="eyebrow">Acceso al piloto</p><h1>Acceso pendiente</h1>
      <p className="description" role="status">El acceso todavía no está disponible. Contacta al responsable del piloto.</p>
    </section></main>;
}
