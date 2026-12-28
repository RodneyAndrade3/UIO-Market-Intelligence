import { it, expect, vi } from 'vitest';
import { createStudyClient } from './studyClient.js';
import { verifiedGaps, gapDecision, eligibleRows } from './gaps.js';

const id = crypto.randomUUID();
const revision = { studyVersion: 2, controlEpoch: 3, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 };
const key = { studyId: id, studyVersion: 2, evidenceVersion: 0 };
const ref = () => ({ id: crypto.randomUUID(), version: 7 });
function assessment() {
  const observations = [0, null, 4].map(amount => ({
    topic: 'PRICES', studyId: id, evidence: ref(), source: ref(), accepted: true, conflicting: amount === 4,
    sourceRights: 'Synthetic', observedOn: '2026-11-01', price: { amount, unknownReason: amount == null ? 'Missing' : null },
  }));
  const context = { coverage: 'SYNTHETIC', activity: 'cafeteria', objective: 'Compare', area: 'Quito' };
  const gap = { topic: 'PRICES', priority: 'HIGH', reason: 'Missing', consequence: 'Unreliable', suggestedSource: 'Menu',
    action: 'Collect', audienceHypotheses: [], relatedEvidence: observations.map(row => row.evidence) };
  return { cut: { key: { ...key }, context, observations }, revision: 4, superseded: false,
    recommendations: [{ state: 'IN_PROGRESS', gap, action: gap.action, decisions: [] }] };
}

it('sends only the expected study headers and owner decision, never a local evidence cut', async () => {
  const request = vi.fn(async () => Response.json({}));
  const client = createStudyClient(request, '/api/v1/account', { access_token: 'fixture' }, () => true, vi.fn());
  const api = client.gaps(id, revision);
  await api.assess();
  await api.read(key);
  const plan = assessment();
  const decision = gapDecision(plan, plan.recommendations[0], 'COMPLETE', 'Field visit');
  await api.decide(decision);
  const root = '/api/v1/studies/' + id + '/analysis/gaps';
  expect(request.mock.calls.map(call => call[0])).toEqual([root + '/assess',
    root + '?studyVersion=2&evidenceVersion=0', root + '/decisions']);
  expect(request.mock.calls[0][1]).toMatchObject({ method: 'POST', body: '{}', credentials: 'omit', cache: 'no-store',
    headers: { 'X-Study-Version': '2', 'X-Study-Control-Epoch': '3', 'X-Study-Scope': revision.scopeReference,
      'X-Study-Scope-Version': '1', Authorization: 'Bearer fixture' } });
  expect(JSON.parse(request.mock.calls[2][1].body)).toEqual({ expectedRevision: 4, topic: 'PRICES',
    studyVersion: 2, evidenceVersion: 0, action: 'COMPLETE', text: 'Field visit' });
});

it('keeps zero eligible and blocks unknown or conflicting prices and missing outcomes', () => {
  const { plan } = verifiedGaps({ plan: assessment() }, id, 2);
  const [item] = plan.recommendations;
  const [zero, unknown, conflict] = plan.cut.observations;
  expect(eligibleRows(plan, item)).toEqual([zero]);
  expect(gapDecision(plan, item, 'COMPLETE', '', zero.evidence.id)).toMatchObject({
    evidenceId: zero.evidence.id, evidenceRevision: 7, evidenceVersion: 0,
  });
  for (const link of ['', unknown.evidence.id, conflict.evidence.id]) {
    expect(() => gapDecision(plan, item, 'COMPLETE', ' ', link)).toThrow();
  }
  expect(() => gapDecision(plan, item, 'DISMISS')).toThrow();
  plan.superseded = true;
  expect(() => gapDecision(plan, item, 'COMPLETE', 'Done')).toThrow();
});

it.each([
  p => { p.cut.key.studyId = crypto.randomUUID(); },
  p => { p.cut.key.studyVersion++; },
  p => { p.cut.key.evidenceVersion = 3; },
  p => { p.cut.observations[0].accepted = false; },
  p => { p.cut.observations[0].studyId = crypto.randomUUID(); },
  p => { p.cut.observations[0].sourceRights = ''; },
  p => { p.cut.observations[1].price.unknownReason = null; },
  p => { p.recommendations[0].gap.relatedEvidence = [ref()]; },
  p => { p.recommendations[0].state = 'MISSING'; },
  p => { p.recommendations.push(p.recommendations[0]); },
])('rejects invalid or mismatched plans (%#)', change => {
  const plan = assessment();
  change(plan);
  expect(() => verifiedGaps({ plan }, id, 2, key)).toThrow();
});

it('rejects a proposal without an accepted customers action', () => {
  expect(() => verifiedGaps({ plan: assessment(), suggestedSurvey: {} }, id, 2)).toThrow();
});

it.each([400, 404, 409, 413, 429, 503])('handles HTTP %s without leaking response content', async status => {
  const client = createStudyClient(async () => new Response('private details', { status }),
    '/api/v1/account', { access_token: 'fixture' }, () => true, vi.fn());
  await expect(client.gaps(id, revision).assess()).rejects.toThrow(/^(?!.*private)/);
});
