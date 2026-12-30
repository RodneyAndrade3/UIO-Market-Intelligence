import { expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { NewStudy } from './NewStudy.jsx';

function setup() {
  const create = vi.fn();
  const cancel = vi.fn();
  const created = vi.fn();
  render(<NewStudy client={{ create }} header={<header />} cancel={cancel} created={created} />);
  return {
    create, cancel, created, idea: screen.getByLabelText('Idea de negocio'),
    objective: screen.getByLabelText('Objetivo del estudio'), audience: screen.getByLabelText(/Público propuesto/),
    submit: screen.getByRole('button', { name: 'Crear estudio' }),
  };
}

const enter = (input, value) => fireEvent.input(input, { target: { value } });

it('provides contextual advice locally without changing the draft', () => {
  const { create, idea, objective, audience } = setup();
  expect(screen.queryByRole('button', { name: 'Elegir ubicación' })).toBeNull();
  enter(idea, 'Café');
  for (const [control, advice] of [[objective, 'Un buen objetivo'], [audience, '¿Para quién es?'],
    [screen.getByText('Datos sintéticos de cafeterías'), 'Una zona fija'], [idea, 'Tu idea de negocio']]) {
    fireEvent.focus(control);
    expect(screen.getByRole('heading', { name: advice })).toBeTruthy();
  }
  expect(idea.value).toBe('Café');
  expect(create).not.toHaveBeenCalled();
});

it('focuses the first blank required field and accepts an empty audience', async () => {
  const { create, created, idea, objective, submit } = setup();
  enter(idea, '   ');
  fireEvent.click(submit);
  expect(document.activeElement).toBe(idea);
  enter(idea, ' Café ');
  enter(objective, '\n ');
  fireEvent.click(submit);
  expect(document.activeElement).toBe(objective);
  expect(screen.getByRole('alert').textContent).toMatch(/objetivo/);
  expect(create).not.toHaveBeenCalled();
  create.mockResolvedValue({ id: 'new' });
  enter(objective, ' Comparar precios ');
  fireEvent.click(submit);
  await waitFor(() => expect(created).toHaveBeenCalledWith({ id: 'new' }));
  expect(create).toHaveBeenCalledWith({ businessIdea: 'Café', objective: 'Comparar precios', proposedAudience: '' }, expect.any(String));
});

it('retains input on failure, reuses the receipt on retry and replaces it for edits', async () => {
  const { create, idea, objective, audience, submit } = setup();
  create.mockRejectedValue(new TypeError('offline'));
  enter(idea, 'Café');
  enter(objective, 'Precios');
  for (let i = 0; i < 3; i++) {
    if (i === 2) enter(audience, ' Vecinos ');
    fireEvent.click(submit);
    expect((await screen.findByRole('alert')).textContent).toMatch(/conexión/);
    expect(idea.value).toBe('Café');
  }
  const [first, retry, edit] = create.mock.calls;
  expect(retry[1]).toBe(first[1]);
  expect(edit[1]).not.toBe(first[1]);
  expect(edit[0].proposedAudience).toBe('Vecinos');
});

it('prevents duplicate submission and cancellation while the request is pending', async () => {
  const { create, created, cancel, idea, objective, submit } = setup();
  let finish;
  create.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
  enter(idea, 'Café');
  enter(objective, 'Precios');
  fireEvent.click(submit);
  fireEvent.click(submit);
  fireEvent.click(screen.getByText('Cancelar'));
  fireEvent.keyDown(idea, { key: 'Escape' });
  expect(create).toHaveBeenCalledTimes(1);
  expect(cancel).not.toHaveBeenCalled();
  finish({ id: 'new' });
  await waitFor(() => expect(created).toHaveBeenCalledTimes(1));
});

it('supports keyboard cancellation without creating a study', () => {
  const { create, cancel, idea } = setup();
  fireEvent.keyDown(idea, { key: 'Escape' });
  expect(cancel).toHaveBeenCalledTimes(1);
  expect(create).not.toHaveBeenCalled();
});
