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
  const request = vi.fn(() => new Promise(resolve => { finish = resolve; }));
  render(<AccessView model={createAuthModel(auth, request)} />);
  await waitFor(() => expect(screen.getByRole('button', { name: 'Iniciar sesión' }).disabled).toBe(false));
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
  expect(screen.queryByRole('button', { name: 'Crear estudio' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
  await screen.findByRole('heading', { name: 'Inicia sesión' });
  expect(auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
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
