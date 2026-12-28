import React from 'react';
import { it, expect, vi } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { AccessView, ConfigurationView } from './AccessView.jsx';
import { createAuthModel } from '../models/authModel.js';
import { createOAuthModel } from '../models/oauthModel.js';

it('renders a labelled sign-in form, a protected view after approval, and sign-out', async () => {
  let finish;
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: null } }),
    signInWithPassword: vi.fn(async () => ({ data: { session: { access_token: 'ui-test-only', expires_at: Math.floor(Date.now() / 1000) + 300 } } })),
    signOut: vi.fn(async () => ({ error: null })),
  };
  const request = vi.fn(async () => ({ ok: true, status: 200, json: async () => ({ studies: [], hasMore: false }) }))
    .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  render(<AccessView model={createAuthModel(auth, request)} />);
  await waitFor(() => expect(screen.getByRole('button', { name: 'Iniciar sesión' }).disabled).toBe(false));
  expect(screen.queryByRole('button', { name: 'Crear cuenta' })).toBeNull();
  expect(screen.getByText('Solicita una invitación si aún no tienes acceso.')).toBeTruthy();
  fireEvent.change(screen.getByLabelText('Correo electrónico'), { target: { value: 'invited@example.test' } });
  fireEvent.change(screen.getByLabelText('Contraseña'), { target: { value: 'ui-test-password' } });
  fireEvent.click(screen.getByRole('button', { name: 'Mostrar contraseña' }));
  expect(screen.getByLabelText('Contraseña').type).toBe('text');
  fireEvent.click(screen.getByRole('button', { name: 'Ocultar contraseña' }));
  expect(screen.getByLabelText('Contraseña').type).toBe('password');
  fireEvent.click(screen.getByRole('button', { name: 'Iniciar sesión' }));
  expect(screen.getByRole('button', { name: 'Iniciando sesión…' }).disabled).toBe(true);
  await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  expect(screen.queryByText('Mis estudios')).toBeNull();
  expect(screen.getByLabelText('Contraseña').value).toBe('');
  expect(screen.getByLabelText('Contraseña').disabled).toBe(true);
  finish({ ok: true, status: 200, json: async () => ({ accountId: 'ui-test-account', roles: ['STUDY_OWNER'] }) });
  await screen.findByRole('heading', { name: 'Mis estudios' });
  await screen.findByText('Aún no has creado estudios.');
  expect(screen.getByRole('button', { name: 'Nuevo estudio' })).toBeTruthy();
  expect(request).toHaveBeenLastCalledWith('/api/v1/studies?offset=0',
    expect.objectContaining({ headers: { Authorization: 'Bearer ui-test-only' } }));
  fireEvent.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
  await screen.findByRole('heading', { name: 'Inicia sesión' });
  expect(auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
  expect(screen.queryByRole('button', { name: 'Nuevo estudio' })).toBeNull();
});

it('allows a verified non-owner to sign out without requesting private studies', async () => {
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: { access_token: 'test-operator', expires_at: Math.floor(Date.now() / 1000) + 300 } } }),
    signOut: vi.fn(async () => ({ error: null })),
  };
  const request = vi.fn(async () => ({ ok: true, status: 200, json: async () => ({ accountId: 'operator', roles: ['OPERATOR'] }) }));
  render(<AccessView model={createAuthModel(auth, request)} registrationEnabled register={vi.fn()} />);
  await screen.findByText(/Esta cuenta no tiene el rol/);
  expect(request.mock.calls.map(([url]) => url)).toEqual([
    expect.stringMatching(/\/account$/), expect.stringMatching(/\/audit\/access$/),
  ]);
  expect(screen.queryByRole('button', { name: 'Consultar auditoría' })).toBeNull();
  expect(screen.queryByRole('button', { name: 'Nuevo estudio' })).toBeNull();
  expect(screen.queryByRole('button', { name: 'Ver pendientes' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
  await screen.findByRole('heading', { name: 'Inicia sesión' });
  expect(screen.getByRole('button', { name: 'Crear cuenta' })).toBeTruthy();
});

it('shows a pending state without suggesting a simulated login is available', () => {
  render(<ConfigurationView />);
  expect(screen.getByRole('heading', { name: 'Acceso pendiente' })).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
});

it('offers sign-out for a rejected OAuth session without ever rendering protected content', async () => {
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: { access_token: 'isolated-oauth-test-only', expires_at: Math.floor(Date.now()/1000)+300 } } }),
    signOut: vi.fn(async () => ({ error: null })),
  };
  render(<AccessView model={createAuthModel(auth, async () => ({ ok: false, status: 401 }))} />);
  fireEvent.click(await screen.findByRole('button', { name: 'Cerrar sesión' }));
  await waitFor(() => expect(auth.signOut).toHaveBeenCalledWith({ scope: 'local' }));
  expect(screen.queryByRole('heading', { name: 'Mis estudios' })).toBeNull();
  await waitFor(() => expect(screen.queryByRole('button', { name: 'Cerrar sesión' })).toBeNull());
});

it.each([401, 503])('requires sign-out before registering after account lookup returns %i', async status => {
  let finish;
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: { access_token: 'previous-test', expires_at: Math.floor(Date.now()/1000)+300 } } }),
    signOut: vi.fn().mockResolvedValueOnce({ error: new Error('offline') })
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; })),
  };
  const register = vi.fn();
  const model = createAuthModel(auth, async () => ({ ok: false, status }), globalThis, { emailEnrollment: true });
  render(<AccessView model={model} registrationEnabled register={register} />);
  await screen.findByRole('alert');
  expect(screen.queryByRole('button', { name: 'Crear cuenta' })).toBeNull();
  expect(screen.queryByText(/Solicita una invitación/)).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
  const retry = await screen.findByRole('button', { name: 'Reintentar cierre remoto' });
  expect(screen.queryByRole('button', { name: 'Crear cuenta' })).toBeNull();
  fireEvent.click(retry);
  expect(auth.signOut).toHaveBeenCalledTimes(2);
  expect(screen.queryByRole('button', { name: 'Crear cuenta' })).toBeNull();
  expect(screen.queryByText('Mis estudios')).toBeNull();
  finish({ error: null });
  fireEvent.click(await screen.findByRole('button', { name: 'Crear cuenta' }));
  expect(screen.getByRole('heading', { name: 'Crea tu cuenta' })).toBeTruthy();
  expect(register).not.toHaveBeenCalled();
});

it('renders both enabled providers, redirects safely and keeps private content hidden on errors', async () => {
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: null } }),
    signInWithOAuth: vi.fn(async () => ({ error: { message: 'private-provider-detail' } })),
  };
  const oauth = createOAuthModel(auth, { url: 'https://project.example.test', key: 'sb_publishable_test_only' },
    async () => ({ ok: true, json: async () => ({ external: { google: true, azure: true } }) }), 'http://localhost:3000');
  render(<React.StrictMode><AccessView model={createAuthModel(auth)} oauth={oauth} /></React.StrictMode>);
  fireEvent.click(await screen.findByRole('button', { name: 'Continuar con Google' }));
  await screen.findByRole('alert');
  expect(screen.getByRole('button', { name: 'Continuar con Microsoft' }).disabled).toBe(false);
  expect(screen.queryByText('private-provider-detail')).toBeNull();
  expect(screen.queryByRole('heading', { name: 'Mis estudios' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Continuar con Microsoft' }));
  await waitFor(() => expect(auth.signInWithOAuth).toHaveBeenCalledTimes(2));
  expect(auth.signInWithOAuth).toHaveBeenLastCalledWith({ provider: 'azure', options: {
    redirectTo: 'http://localhost:3000/access/callback', scopes: 'email',
  } });
});

it('never restores the protected view from a pending provider login after SIGNED_OUT', async () => {
  let notify, finish;
  const auth = {
    onAuthStateChange: callback => { notify = callback; return { data: { subscription: { unsubscribe() {} } } }; },
    getSession: async () => ({ data: { session: null } }),
    signInWithPassword: () => new Promise(resolve => { finish = resolve; }),
  };
  const request = vi.fn();
  render(<AccessView model={createAuthModel(auth, request)} />);
  await waitFor(() => expect(screen.getByRole('button', { name: 'Iniciar sesión' }).disabled).toBe(false));
  fireEvent.change(screen.getByLabelText('Correo electrónico'), { target: { value: 'invited@example.test' } });
  fireEvent.change(screen.getByLabelText('Contraseña'), { target: { value: 'test-only-password' } });
  fireEvent.click(screen.getByRole('button', { name: 'Iniciar sesión' }));
  const { act } = await import('@testing-library/react');
  await act(async () => {
    notify('SIGNED_OUT', null);
    finish({ data: { session: { access_token: 'isolated-test-only', expires_at: Math.floor(Date.now() / 1000) + 300 } } });
  });
  expect(screen.queryByRole('heading', { name: 'Mis estudios' })).toBeNull();
  expect(request).not.toHaveBeenCalled();
});

async function openRegistration(register) {
  const auth = {
    onAuthStateChange: () => ({ data: { subscription: { unsubscribe() {} } } }),
    getSession: async () => ({ data: { session: null } }),
    signInWithPassword: vi.fn(),
  };
  render(<AccessView model={createAuthModel(auth)} registrationEnabled register={register} />);
  const button = screen.getByRole('button', { name: 'Crear cuenta' });
  await waitFor(() => expect(button.disabled).toBe(false));
  fireEvent.click(button);
  expect(screen.getByRole('heading', { name: 'Crea tu cuenta' })).toBeTruthy();
  fireEvent.change(screen.getByLabelText('Correo electrónico'), { target: { value: 'owner@example.test' } });
  fireEvent.change(screen.getByLabelText('Contraseña'), { target: { value: 'password-test-only' } });
  return auth;
}

it('checks confirmation locally and clears both passwords when returning to login', async () => {
  const register = vi.fn();
  await openRegistration(register);
  const confirmation = screen.getByLabelText('Repite la contraseña');
  expect(confirmation.autocomplete).toBe('new-password');
  fireEvent.change(confirmation, { target: { value: 'mismatch' } });
  fireEvent.click(screen.getByRole('button', { name: 'Crear cuenta' }));
  expect(screen.getByRole('alert').textContent).toContain('Las contraseñas no coinciden.');
  expect(document.activeElement).toBe(confirmation);
  expect(register).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: 'Iniciar sesión' }));
  expect(screen.getByLabelText('Contraseña').value).toBe('');
  expect(screen.getByLabelText('Contraseña').autocomplete).toBe('current-password');
  fireEvent.click(screen.getByRole('button', { name: 'Crear cuenta' }));
  expect(screen.getByLabelText('Repite la contraseña').value).toBe('');
  expect(screen.queryByRole('alert')).toBeNull();
});

it('shows neutral confirmation instructions and never signs in on registration alone', async () => {
  let finish;
  const register = vi.fn(() => new Promise(resolve => { finish = resolve; }));
  const auth = await openRegistration(register);
  fireEvent.change(screen.getByLabelText('Repite la contraseña'), { target: { value: 'password-test-only' } });
  fireEvent.click(screen.getByRole('button', { name: 'Crear cuenta' }));
  expect(screen.getByRole('button', { name: 'Creando cuenta…' }).disabled).toBe(true);
  expect(screen.getByLabelText('Contraseña').value).toBe('');
  expect(screen.getByLabelText('Repite la contraseña').value).toBe('');
  expect(register).toHaveBeenCalledWith('owner@example.test', 'password-test-only');
  finish(true);
  await screen.findByRole('heading', { name: 'Revisa tu correo' });
  expect(screen.getByRole('status').textContent).toContain('Si recibes un enlace de confirmación');
  expect(auth.signInWithPassword).not.toHaveBeenCalled();
  expect(screen.queryByRole('heading', { name: 'Mis estudios' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Volver al inicio de sesión' }));
  expect(screen.getByLabelText('Correo electrónico').value).toBe('owner@example.test');
  expect(screen.getByLabelText('Contraseña').value).toBe('');
});

it.each([async () => false, async () => { throw new Error('private-provider-detail'); }])(
  'allows a retry without exposing provider errors or opening a private session', async register => {
    await openRegistration(register);
    fireEvent.change(screen.getByLabelText('Repite la contraseña'), { target: { value: 'password-test-only' } });
    fireEvent.click(screen.getByRole('button', { name: 'Crear cuenta' }));
    expect((await screen.findByRole('alert')).textContent).toBe('No se pudo completar la solicitud. Inténtalo de nuevo.');
    expect(screen.getByRole('button', { name: 'Crear cuenta' }).disabled).toBe(false);
    expect(screen.queryByText('private-provider-detail')).toBeNull();
    expect(screen.queryByRole('heading', { name: 'Mis estudios' })).toBeNull();
  }
);
