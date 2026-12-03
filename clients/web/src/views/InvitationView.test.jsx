import React from 'react';
import { it, expect, vi } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { InvitationView } from './InvitationView.jsx';
import { createInvitationModel } from '../models/invitationModel.js';

it('requires matching passwords, clears input and shows enrollment completion', async () => {
  const auth = {
    verifyOtp: vi.fn(async () => ({ data: { session: {}, user: {} }, error: null })),
    updateUser: vi.fn(async () => ({ error: null })), signOut: vi.fn(async () => ({ error: null })),
    getUser: vi.fn(async () => ({ data: { user: { email: 'invited@example.test', email_confirmed_at: '2026-01-01T00:00:00Z' } } })),
  };
  const model = createInvitationModel(auth, { tokenHash: 'isolated_invitation_hash_for_tests' });
  render(<React.StrictMode><InvitationView model={model} /></React.StrictMode>);
  const password = await screen.findByLabelText('Nueva contraseña');
  const confirm = screen.getByLabelText('Repite la contraseña');
  fireEvent.change(password, { target: { value: 'isolated-test-password' } });
  fireEvent.change(confirm, { target: { value: 'different-test-password' } });
  fireEvent.click(screen.getByRole('button', { name: 'Guardar contraseña' }));
  expect(screen.getByRole('alert').textContent).toBe('Las contraseñas no coinciden.');
  expect(auth.updateUser).not.toHaveBeenCalled();
  fireEvent.change(confirm, { target: { value: 'isolated-test-password' } });
  fireEvent.click(screen.getByRole('button', { name: 'Guardar contraseña' }));
  await screen.findByRole('heading', { name: 'Contraseña guardada' });
  expect(auth.verifyOtp).toHaveBeenCalledTimes(1);
  expect(auth.updateUser).toHaveBeenCalledExactlyOnceWith({ password: 'isolated-test-password' });
  expect(screen.getByRole('link', { name: 'Ir al acceso' }).getAttribute('href')).toBe('/');
});

it('does not offer enrollment for invalid invitations', async () => {
  const model = createInvitationModel({ verifyOtp: vi.fn() }, null);
  render(<InvitationView model={model} />);
  await waitFor(() => expect(screen.getByRole('alert').textContent).toContain('no es válida o expiró'));
  expect(screen.queryByLabelText('Nueva contraseña')).toBeNull();
});
