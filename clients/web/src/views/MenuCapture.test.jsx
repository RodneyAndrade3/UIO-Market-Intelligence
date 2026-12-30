import { it, expect, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import MenuCapture from './MenuCapture.jsx';

it('keeps catalog terms locked and rechecks rights before attributing an observation', async () => {
  const place = { id: crypto.randomUUID(), name: 'Cafetería sintética' };
  const menu = { establishmentId: place.id, name: place.name, reference: 'Fuente local', license: 'Prueba',
    attribution: 'Catálogo sintético', approvalReference: 'Aprobado', storage: true, display: true, redistribution: true,
    revoked: false, observedOn: '2025-01-01', validUntil: '2099-01-01T00:00:00Z', text: 'Capuchino $3.00' };
  const request = vi.fn().mockResolvedValueOnce(Response.json([menu]))
    .mockResolvedValueOnce(Response.json([{ ...menu, revoked: true }]));
  const save = vi.fn();
  // jsdom does not implement modal dialogs. Chromium covers the native behavior.
  HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  HTMLDialogElement.prototype.close = function () { this.open = false; };
  vi.stubEnv('VITE_MENU_CATALOG_URL', 'https://catalog.example.test/feed');
  vi.stubGlobal('fetch', request);
  try {
    render(<MenuCapture places={[place]} mode="catalog" save={save} close={vi.fn()} />);
    fireEvent.click(screen.getByText('Consultar menú'));
    expect((await screen.findByLabelText('Producto')).disabled).toBe(true);
    expect(screen.getByLabelText('Precio (USD)').disabled).toBe(true);
    expect(screen.getByLabelText('Fuente o referencia').readOnly).toBe(true);
    expect(screen.queryByText(/Añadir producto/)).toBeNull();
    fireEvent.click(screen.getByLabelText(/Revisé cada producto/));
    fireEvent.click(screen.getByText('Confirmar y publicar'));
    expect(await screen.findByText(/permisos cambiaron/)).toBeTruthy();
    expect(request).toHaveBeenCalledTimes(2);
    expect(save).not.toHaveBeenCalled();
  } finally {
    cleanup();
    delete HTMLDialogElement.prototype.showModal;
    delete HTMLDialogElement.prototype.close;
    vi.unstubAllEnvs();
    vi.unstubAllGlobals();
  }
});
