import { it, expect, vi } from 'vitest';
import { fireEvent, render, screen } from '@testing-library/react';
import PublicSurvey from './PublicSurvey.jsx';

it('requires consent, locks the payload on a lost response and shows only a confirmed receipt', async () => {
  const form = { title: 'Mi encuesta', version: 3, noticeVersion: 'v1',
    prompts: [{ prompt: '¿Bebida?', type: 'SINGLE_CHOICE', mandatory: true, options: ['Café', 'Té'] }] };
  const receipt = { id: crypto.randomUUID(), recordedAt: new Date().toISOString() };
  const request = vi.fn().mockResolvedValueOnce(Response.json(form))
    .mockRejectedValueOnce(new TypeError('offline')).mockResolvedValueOnce(Response.json(receipt));
  vi.stubGlobal('fetch', request);
  try {
    render(<PublicSurvey fragment={'#/survey/' + 'A'.repeat(43)} />);
    fireEvent.click(await screen.findByLabelText('Café'));
    fireEvent.click(screen.getByText('Enviar respuestas'));
    expect(request).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByLabelText(/He leído el aviso/));
    fireEvent.click(screen.getByText('Enviar respuestas'));
    const retry = await screen.findByText('Reintentar envío');
    expect(screen.getByLabelText('Té').matches(':disabled')).toBe(true);
    fireEvent.click(retry);
    expect(await screen.findByText(receipt.id)).toBeTruthy();
    expect(request.mock.calls[1][1].body).toBe(request.mock.calls[2][1].body);
    expect(JSON.parse(request.mock.calls[2][1].body).submission.answers).toEqual([{ position: 1, values: ['Café'] }]);
  } finally { vi.unstubAllGlobals(); }
});

it.each([400, 413])('allows correcting an initial HTTP %s rejection and keeps ambiguous retries locked', async status => {
  const form = { title: 'Test', version: 1, noticeVersion: 'v1',
    prompts: [{ prompt: 'Drink?', type: 'TEXT', mandatory: true, options: [] }] };
  const request = vi.fn().mockResolvedValueOnce(Response.json(form))
    .mockResolvedValueOnce(new Response(null, { status }))
    .mockRejectedValueOnce(new TypeError('offline'))
    .mockResolvedValueOnce(new Response(null, { status }));
  vi.stubGlobal('fetch', request);
  try {
    render(<PublicSurvey fragment={'#/survey/' + 'B'.repeat(43)} />);
    const answer = await screen.findByLabelText('Drink?');
    fireEvent.change(answer, { target: { value: 'Coffee' } });
    fireEvent.click(screen.getByLabelText(/He le/));
    fireEvent.click(screen.getByText('Enviar respuestas'));
    await screen.findByRole('alert');
    expect(answer.matches(':disabled')).toBe(false);
    expect(answer.value).toBe('Coffee');
    fireEvent.change(answer, { target: { value: 'Tea' } });
    fireEvent.click(screen.getByText('Enviar respuestas'));
    fireEvent.click(await screen.findByText(/Reintentar env/));
    await screen.findByRole('alert');
    expect(answer.matches(':disabled')).toBe(true);
    expect(request.mock.calls[2][1].body).toBe(request.mock.calls[3][1].body);
    expect(JSON.parse(request.mock.calls[2][1].body).submission.answers[0].values).toEqual(['Tea']);
  } finally { vi.unstubAllGlobals(); }
});
