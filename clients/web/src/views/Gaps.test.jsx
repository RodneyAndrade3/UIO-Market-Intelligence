import { vi, it, expect } from 'vitest';
import { render, screen, fireEvent } from '@testing-library/react';
import Gaps from './Gaps.jsx';

const study = { id: crypto.randomUUID(), businessIdea: 'Mi cafetería' };
const scope = { revision: { studyVersion: 1 } };
const key = { studyId: study.id, studyVersion: 1, evidenceVersion: 0 };
const gap = { topic: 'CUSTOMERS', priority: 'HIGH', reason: 'No accepted observations for this topic.',
  consequence: 'Unknown', suggestedSource: 'Survey', action: 'Ask', relatedEvidence: [],
  audienceHypotheses: ['Local residents'] };
function reply(state = 'PROPOSED', revision = 1) {
  return { plan: { revision, superseded: state === 'SUPERSEDED',
    cut: { key, context: { activity: 'cafeteria', area: 'Quito', coverage: 'SYNTHETIC', objective: 'Check' }, observations: [] },
    recommendations: [{ state, gap, action: 'Ask', decisions: [] }] } };
}
function renderScreen(api, surveys) {
  const back = vi.fn();
  render(<Gaps back={back} study={study} scope={scope} client={{ gaps: () => api, surveys }} />);
  fireEvent.click(screen.getByText('Evaluar evidencias'));
}

it('does not fabricate findings on failure and keeps superseded plans read-only', async () => {
  const assess = vi.fn().mockRejectedValueOnce(new Error('Offline')).mockResolvedValueOnce(reply('SUPERSEDED'));
  renderScreen({ assess });
  await screen.findByRole('alert');
  expect(screen.queryByText('Hipótesis de público')).toBeNull();
  fireEvent.click(screen.getByText('Actualizar análisis'));
  await screen.findByText(/Esta versión fue sustituida/);
  expect(screen.queryByText('Aceptar acción')).toBeNull();
});

it('preserves typed changes on a conflict and never replays a decision automatically', async () => {
  const decide = vi.fn().mockRejectedValueOnce(new Error('Conflicto'));
  renderScreen({ assess: async () => reply(), decide });
  fireEvent.click(await screen.findByText('Editar acción'));
  const field = screen.getByLabelText('Editar acción');
  fireEvent.change(field, { target: { value: 'Mi propuesta' } });
  expect(screen.getByText('Actualizar análisis').disabled).toBe(true);
  fireEvent.click(screen.getByText('Guardar acción'));
  await screen.findByRole('alert');
  expect(screen.getByDisplayValue('Mi propuesta')).toBeTruthy();
  expect(decide).toHaveBeenCalledExactlyOnceWith({ action: 'EDIT', studyVersion: 1, evidenceVersion: 0,
    expectedRevision: 1, topic: 'CUSTOMERS', text: 'Mi propuesta' });
});

it('opens a suggestion in the existing editor without creating or publishing a survey', async () => {
  const proposal = { title: 'Encuesta sugerida', recruitment: { audience: 'Adultos', method: 'Visita',
    samplingRationale: 'Muestra limitada', responseTarget: null }, questions: [
    { prompt: 'Opinión', purpose: 'Explorar', rationale: 'Faltan datos', type: 'TEXT', options: [], mandatory: false }] };
  const create = vi.fn();
  const publish = vi.fn();
  const decide = async () => ({ ...reply('ACCEPTED', 2), suggestedSurvey: proposal });
  renderScreen({ assess: async () => reply(), decide }, () => ({ list: async () => ({ items: [] }), create, publish }));
  expect(await screen.findByText('Residentes de la zona')).toBeTruthy();
  fireEvent.click(screen.getByText('Aceptar acción'));
  fireEvent.click(await screen.findByText('Revisar propuesta de encuesta'));
  await screen.findByText('Crea tu primera encuesta');
  fireEvent.click(screen.getByText('Usar propuesta de análisis'));
  expect(screen.getByLabelText('Título de la encuesta').value).toBe('Encuesta sugerida');
  expect(screen.getByLabelText('Pregunta').value).toBe('Opinión');
  expect(create).not.toHaveBeenCalled();
  expect(publish).not.toHaveBeenCalled();
});

it('requires a confirmation for dismissal, then hides the plan when access is withdrawn', async () => {
  const decide = vi.fn().mockResolvedValueOnce(reply('DISMISSED', 2));
  const read = vi.fn().mockRejectedValueOnce(new Error('Acceso revocado'));
  renderScreen({ assess: async () => reply(), read, decide });
  fireEvent.click(await screen.findByText('Descartar acción'));
  expect(decide).not.toHaveBeenCalled();
  fireEvent.click(screen.getByText('Confirmar descarte'));
  await screen.findByText(/Descartada · Prioridad/);
  expect(screen.queryByText('Aceptar acción')).toBeNull();
  fireEvent.click(screen.getByText('Consultar esta versión'));
  await screen.findByText('Acceso revocado');
  expect(read).toHaveBeenCalledWith(key);
  expect(screen.queryByText('Residentes de la zona')).toBeNull();
  expect(screen.queryByText('Historial de decisiones')).toBeNull();
});
