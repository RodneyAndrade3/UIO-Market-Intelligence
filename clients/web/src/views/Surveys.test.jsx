import { it, expect, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import Surveys from './Surveys.jsx';

const study = { id: crypto.randomUUID(), businessIdea: 'Café' };
const scope = { revision: { studyVersion: 1, controlEpoch: 2, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const content = { title: 'Preferencias', recruitment: { audience: 'Clientes', method: 'Cartel en caja' },
  questions: [{ type: 'TEXT', options: [], prompt: '¿Bebida?', mandatory: true, purpose: 'Preferencias', rationale: 'Menú' }] };
const row = { id: crypto.randomUUID(), studyId: study.id, version: 2, content, status: 'DRAFT' };

function owner(api) {
  const client = { surveys: vi.fn(() => api) };
  render(<Surveys client={client} study={study} scope={scope} back={vi.fn()} />);
  expect(client.surveys).toHaveBeenCalledWith(study.id, scope.revision);
}

it('keeps the list disabled while the optional gateway is unavailable, then recovers', async () => {
  const list = vi.fn().mockRejectedValueOnce(new TypeError('offline')).mockResolvedValueOnce({ items: [] });
  owner({ list });
  expect(await screen.findByRole('alert')).toBeTruthy();
  expect(screen.getByText('Nueva encuesta').disabled).toBe(true);
  fireEvent.click(screen.getByText('Actualizar encuestas'));
  expect(await screen.findByText('Crea tu primera encuesta')).toBeTruthy();
  expect(screen.getByText('Nueva encuesta').disabled).toBe(false);
});

it('approves only the selected saved version after explicit confirmation and preserves review after conflict', async () => {
  const approve = vi.fn().mockRejectedValueOnce(new Error('Actualiza las encuestas.'))
    .mockResolvedValueOnce({ ...row, status: 'APPROVED' });
  owner({ list: async () => ({ items: [row] }), approve });
  fireEvent.click(await screen.findByText(row.content.title));
  expect(screen.getByText('Aprobar versión').disabled).toBe(true);
  fireEvent.click(screen.getByLabelText(/Confirmo el público/));
  fireEvent.click(screen.getByText('Aprobar versión'));
  expect(await screen.findByText('Actualiza las encuestas.')).toBeTruthy();
  expect(approve).toHaveBeenCalledWith(row);
  fireEvent.click(screen.getByText('Aprobar versión'));
  expect(await screen.findByText('Aprobada · Versión 2')).toBeTruthy();
  expect(screen.queryByText('Editar')).toBeNull();
});

it('protects private summaries, distinguishes missing values and requires confirmation before revoking', async () => {
  const summary = vi.fn().mockResolvedValueOnce({ version: 1, questions: [] }).mockResolvedValueOnce({
    version: 2, received: 2, excluded: 1, questions: [{ position: 1, denominator: 0, missing: 1, options: [] }] });
  const revoke = vi.fn(async () => ({}));
  owner({ list: async () => ({ items: [{ ...row, status: 'PUBLISHED' }] }), summary, revoke });
  fireEvent.click(await screen.findByText(row.content.title));
  fireEvent.click(screen.getByText('Resultados'));
  expect(await screen.findByText(/no corresponden/)).toBeTruthy();
  fireEvent.click(screen.getByText('Resultados'));
  expect(await screen.findByText('0 respuestas · 1 sin responder')).toBeTruthy();
  fireEvent.click(screen.getByText('Revocar enlace'));
  expect(revoke).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('Confirmar revocación'));
  expect(await screen.findByText('Revocada · Versión 2')).toBeTruthy();
  expect(revoke).toHaveBeenCalledWith(row.id);
  expect(screen.getByText('Recibidas 2 · Excluidas 1')).toBeTruthy();
});

it('publishes the approved version, copies the fragment link on demand and removes it on refresh', async () => {
  const item = { ...row, status: 'APPROVED' };
  const publish = vi.fn(async () => ({ token: 'X'.repeat(43) }));
  const writeText = vi.fn(async () => {});
  const original = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
  try {
    owner({ list: async () => ({ items: [item] }), publish });
    fireEvent.click(await screen.findByText(row.content.title));
    const deadline = screen.getByLabelText('Cierre (hora local)');
    fireEvent.change(deadline, { target: { value: '2020-01-01T12:00' } });
    fireEvent.click(screen.getByText('Publicar encuesta'));
    expect(publish).not.toHaveBeenCalled();
    fireEvent.change(deadline, { target: { value: '2099-01-01T12:00' } });
    fireEvent.click(screen.getByText('Publicar encuesta'));
    const button = await screen.findByText('Copiar enlace');
    expect(publish).toHaveBeenCalledWith(item, new Date('2099-01-01T12:00').toISOString());
    expect(writeText).not.toHaveBeenCalled();
    fireEvent.click(button);
    expect(await screen.findByText('Enlace copiado')).toBeTruthy();
    expect(writeText).toHaveBeenCalledWith(location.origin + '/#/survey/' + 'X'.repeat(43));
    fireEvent.click(screen.getByText('Actualizar encuestas'));
    expect(screen.queryByLabelText('Enlace para compartir')).toBeNull();
    expect(await screen.findByText('Selecciona una encuesta')).toBeTruthy();
  } finally {
    if (original) Object.defineProperty(navigator, 'clipboard', original);
    else delete navigator.clipboard;
  }
});

it('preserves an unsaved draft during a failed save and blocks navigation until cancellation', async () => {
  const create = vi.fn().mockRejectedValueOnce(new Error('Offline'));
  owner({ list: async () => ({ items: [row] }), create });
  const saved = await screen.findByText(row.content.title);
  fireEvent.click(screen.getByText('Nueva encuesta'));
  const title = screen.getByLabelText(/tulo de la encuesta/);
  fireEvent.change(title, { target: { value: 'New draft' } });
  fireEvent.click(screen.getByText('Guardar borrador'));
  expect(await screen.findByText('Offline')).toBeTruthy();
  expect(title.value).toBe('New draft');
  expect(saved.closest('button').disabled).toBe(true);
  expect(screen.getByText('Actualizar encuestas').disabled).toBe(true);
  expect(screen.getByRole('button', { name: 'Volver al estudio' }).disabled).toBe(true);
  fireEvent.click(screen.getByText('Cancelar'));
  expect(saved.closest('button').disabled).toBe(false);
});
