import React from 'react';
import { it, expect, vi } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { AccessView, ConfigurationView } from './AccessView.jsx';
import { createAuthModel } from '../models/authModel.js';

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
  fireEvent.click(screen.getByRole('button', { name: 'Iniciar sesión' }));
  await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  expect(screen.queryByText('Mis estudios')).toBeNull();
  expect(screen.getByLabelText('Contraseña').value).toBe('');
  expect(screen.getByLabelText('Contraseña').disabled).toBe(true);
  finish({ ok: true, status: 200, json: async () => ({ accountId: 'ui-test-account', roles: ['STUDY_OWNER'] }) });
  await screen.findByRole('heading', { name: 'Mis estudios' });
  expect(screen.queryByRole('button', { name: 'Crear estudio' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
  await screen.findByRole('heading', { name: 'Accede a UIO' });
  expect(auth.signOut).toHaveBeenCalledWith({ scope: 'local' });
});

it('shows a pending state without suggesting a simulated login is available', () => {
  render(<ConfigurationView />);
  expect(screen.getByRole('heading', { name: 'Acceso pendiente' })).toBeTruthy();
  expect(screen.queryByRole('button')).toBeNull();
});
