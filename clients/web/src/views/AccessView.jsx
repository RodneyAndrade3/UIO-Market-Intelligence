import React, { useState } from 'react';
import { useAuthViewModel } from '../viewmodels/useAuthViewModel.js';

export function AccessView({ model }) {
  const { status, account, message, signIn, signOut } = useAuthViewModel(model);
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const loading = status === 'loading';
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
        <form onSubmit={submit}>
          <label htmlFor="email">Correo electrónico</label>
          <input id="email" type="email" autoComplete="username" required value={email}
            onChange={event => setEmail(event.target.value)} disabled={loading} />
          <label htmlFor="password">Contraseña</label>
          <input id="password" type="password" autoComplete="current-password" required value={password}
            onChange={event => setPassword(event.target.value)} disabled={loading} />
          <button type="submit" disabled={loading}>{loading ? 'Comprobando…' : 'Iniciar sesión'}</button>
        </form>
        {message.includes('cierre remoto') && <button type="button" onClick={signOut}>Reintentar cierre remoto</button>}
        <p className="help">Si aún no tienes acceso, solicita una invitación al responsable del piloto.</p>
      </>}
    </section>
    <footer>La evidencia orienta. Tú tomas la decisión.</footer>
  </main>;
}

export function ConfigurationView() {
  return <main><header><span className="brand">UIO<span>Market Intelligence</span></span></header>
    <section className="access"><p className="eyebrow">Acceso al piloto</p><h1>Acceso pendiente</h1>
      <p className="description" role="status">El acceso todavía no está disponible. Contacta al responsable del piloto.</p>
    </section></main>;
}
