import { it, expect, vi } from 'vitest';
import { createStudyClient } from './studyClient.js';
import { publicLink, publicSurvey, shareOrigin, submissionFor, surveyContent } from './surveys.js';

const token = 'Z'.repeat(43);
const fragment = '#/survey/' + token;
const form = { version: 2, noticeVersion: 'v1', prompts: [
  { type: 'TEXT', mandatory: false, options: [] },
  { type: 'MULTIPLE_CHOICE', mandatory: true, options: ['A', 'B'] },
  { type: 'SINGLE_CHOICE', mandatory: false, options: ['C', 'D'] },
] };
const data = obj => {
  const body = new FormData();
  for (const [key, value] of Object.entries(obj)) body.append(key, value);
  return body;
};

it('shares only via an explicit secure web origin for native packages', () => {
  expect(shareOrigin({ MODE: 'native' }, { origin: 'https://localhost' })).toBeNull();
  for (const invalid of ['http://app.test', 'https://u:p@app.test', 'https://app.test/a', 'https://app.test/?key=x']) {
    expect(shareOrigin({ MODE: 'native', VITE_SURVEY_WEB_ORIGIN: invalid })).toBeNull();
  }
  const origin = shareOrigin({ MODE: 'native', VITE_REGISTRATION_WEB_ORIGIN: 'https://app.test' });
  expect(publicLink(origin, token)).toBe('https://app.test/#/survey/' + token);
  expect(() => publicLink(origin, 'wrong')).toThrow();
});

it('omits session, URL credentials and identifiers on both public requests', async () => {
  const request = vi.fn().mockResolvedValueOnce(Response.json(form)).mockResolvedValueOnce(Response.json({ id: 'id' }));
  const api = publicSurvey(fragment, request);
  expect(await api.form()).toEqual(form);
  await expect(api.submit({ requestId: 'id', noticeVersion: 'v1', accepted: false })).rejects.toThrow(/aviso/);
  await api.submit({ requestId: 'id', noticeVersion: 'v1', accepted: true });
  expect(request.mock.calls.map(([url]) => url)).toEqual(['/api/v1/public/surveys/form', '/api/v1/public/surveys/responses']);
  for (const [, options] of request.mock.calls) {
    expect(options).toMatchObject({ credentials: 'omit', cache: 'no-store', redirect: 'error', referrerPolicy: 'no-referrer' });
    expect(options.headers).toEqual({ 'Content-Type': 'application/json' });
    expect(JSON.parse(options.body).token).toBe(token);
  }
});

it('rejects malformed links before network and rejects an unknown participation notice', async () => {
  const request = vi.fn().mockResolvedValue(Response.json({ ...form, noticeVersion: 'future' }));
  for (const id of ['', fragment + '?x', fragment + '/x', fragment.slice(1)]) {
    await expect(publicSurvey(id, request).form()).rejects.toThrow();
  }
  expect(request).not.toHaveBeenCalled();
  await expect(publicSurvey(fragment, request).form()).rejects.toThrow();
});

it.each([400, 404, 409, 429, 503])('handles HTTP %s without displaying raw server details', async status => {
  const request = vi.fn().mockResolvedValue(new Response('internal diagnostics', { status }));
  await expect(publicSurvey(fragment, request).form()).rejects.toThrow(/^(?!.*internal)/);
});

it('requires accepted participation, validates options and keeps one-based positions for omitted prompts', () => {
  const body = data({ 'answer-2': 'B' });
  expect(() => submissionFor(form, body)).toThrow(/aviso/);
  body.append('consent', 'on');
  body.append('answer-2', 'A');
  expect(submissionFor(form, body)).toMatchObject({ version: 2, noticeVersion: 'v1', accepted: true,
    answers: [{ position: 2, values: ['B', 'A'] }] });
  for (const invalid of ['A', 'evil']) {
    const bad = data({ 'answer-2': 'A', consent: 'on' });
    bad.append('answer-2', invalid);
    expect(() => submissionFor(form, bad)).toThrow();
  }
  body.delete('answer-2');
  expect(() => submissionFor(form, body)).toThrow(/pregunta 2/);
});

it('saves title-only drafts and validates rationale, sample target and distinct choices', () => {
  const body = data({ title: ' Café ' });
  expect(surveyContent(body, [])).toEqual({ title: 'Café', questions: [], recruitment: null });
  body.set('audience', 'Vecinos');
  body.set('method', 'Visitas');
  body.set('responseTarget', '500');
  expect(() => surveyContent(body, [])).toThrow();
  body.set('samplingRationale', 'Aforo estimado');
  expect(surveyContent(body, []).recruitment.responseTarget).toBe(500);
  body.set('responseTarget', '501');
  expect(() => surveyContent(body, [])).toThrow();
  body.delete('responseTarget');
  const questions = [{ key: 'q', type: 'SINGLE_CHOICE' }];
  body.set('prompt-q', '¿Bebida?');
  body.set('purpose-q', 'Preferencias');
  expect(() => surveyContent(body, questions)).toThrow();
  body.set('rationale-q', 'Falta definir el menú');
  body.set('options-q', 'Café\nCafé');
  expect(() => surveyContent(body, questions)).toThrow();
  body.set('options-q', 'Café\nTé');
  expect(surveyContent(body, questions).questions[0].options).toEqual(['Café', 'Té']);
  expect(() => surveyContent(body, Array(21).fill(questions[0]))).toThrow();
});

it('scopes every owner action to the study, current bearer and study revision', async () => {
  const id = crypto.randomUUID();
  const row = { id: crypto.randomUUID(), version: 2 };
  const request = vi.fn(async () => Response.json({}));
  const client = createStudyClient(request, '/api/v1/account', { access_token: 'mock' }, () => true, vi.fn());
  const api = client.surveys(id, { studyVersion: 1, controlEpoch: 2, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 });
  await api.list();
  request.mockResolvedValueOnce(Response.json({ ...row, approval: null }))
    .mockResolvedValueOnce(Response.json({ ...row, approval: null }))
    .mockResolvedValueOnce(Response.json({ ...row, approval: { accountId: 'owner' } }));
  expect((await api.create({})).status).toBe('DRAFT');
  expect((await api.edit(row, {})).status).toBe('DRAFT');
  expect((await api.approve(row)).status).toBe('APPROVED');
  await api.publish(row, '2035-01-01T00:00:00Z');
  await api.close(row.id);
  await api.revoke(row.id);
  await api.summary(row.id);
  expect(request.mock.calls.map(([url]) => url)).toEqual(['', '', '/edit', '/approve', '/publish', '/close', '/revoke', '/summary']
    .map(path => '/api/v1/studies/' + id + '/surveys' + (path ? '/' + row.id + path : '')));
  for (const [, options] of request.mock.calls.slice(1, -1)) {
    expect(options.method).toBe('POST');
    expect(options.headers).toMatchObject({ Authorization: 'Bearer mock', 'X-Study-Version': '1',
      'X-Study-Control-Epoch': '2', 'X-Study-Scope': 'synthetic:quito-pilot', 'X-Study-Scope-Version': '1' });
  }
  expect(JSON.parse(request.mock.calls[3][1].body)).toEqual({ version: 2, audienceConfirmed: true });
});
