import { expect, it, vi, afterEach } from 'vitest';
import { createHash, webcrypto } from 'node:crypto';
import { topics, privatePdf, verifiedReport } from './reports.js';
import { createStudyClient } from './studyClient.js';

const id = crypto.randomUUID();
const ownerAccountId = crypto.randomUUID();
const reportId = crypto.randomUUID();
const current = { version: 2, digest: 'f'.repeat(64), revisionId: crypto.randomUUID() };
const now = new Date().toISOString();
const source = { reference: 'survey', version: '2', observedOn: '2026-10-02', rights: 'authorized' };
const content = {
  reportId, version: 2, revisionId: current.revisionId, geographicCoverage: 'Quito', geographicCaution: 'Limited',
  humanEdits: [], limitations: ['Small sample'],
  study: { id, ownerAccountId, cut: { snapshotId: crypto.randomUUID(), studyVersion: 1, evidenceVersion: 4, cutoff: now } },
  sections: Object.keys(topics).map(topic => topic === 'SURVEYS' ? { topic, missing: false,
    findings: [{ kind: 'SURVEY_RESULT', text: 'One', source, sample: { size: 1, limitations: 'Voluntary' } }] }
    : { topic, missing: true, findings: [] }),
};
const review = { approved: { ...current }, reviewerId: ownerAccountId, reviewedAt: now };
const report = { reportId, status: 'REVIEWED', current, revision: { content, review, digest: current.digest } };
const ticket = 'x'.repeat(43);
afterEach(() => vi.unstubAllGlobals());

it('matches the exact study, revision, source rights, reviewer and survey sample', () => {
  expect(verifiedReport(report, id, 1, reportId, 2)).toBe(report);
  for (const mismatch of [
    r => { r.revision.review.approved.version++; },
    r => { r.revision.review.approved.digest = 'e'.repeat(64); },
    r => { r.revision.review.reviewerId = id; },
    r => { r.revision.content.study.cut.studyVersion++; },
    r => { r.revision.content.sections[6].findings[0].sample.size = 0; },
    r => { r.revision.content.sections[6].findings[0].source.rights = ''; },
    r => { r.revision.content.sections.pop(); },
    r => { r.revision.content.sections[2].topic = 'BUSINESS'; },
  ]) {
    const changed = structuredClone(report);
    mismatch(changed);
    expect(() => verifiedReport(changed, id, 1, reportId, 2)).toThrow(/verificar/);
  }
});
function transfer() {
  vi.stubGlobal('crypto', webcrypto);
  const bytes = new Uint8Array(1024 * 1024 + 10);
  bytes.set(new TextEncoder().encode('%PDF-1.7'));
  const offer = { ticket, size: bytes.length, expiresAt: new Date(Date.now() + 300000).toISOString(),
    sha256: createHash('sha256').update(bytes).digest('hex') };
  const api = { issue: vi.fn(async () => offer), revoke: vi.fn(async () => {}),
    block: vi.fn(async (_, __, offset) => bytes.slice(offset, offset + 1024 * 1024)) };
  return { api, offer };
}
it('reassembles sequential blocks once and checks the PDF digest separately', async () => {
  const { api, offer } = transfer();
  const blob = await privatePdf(api, report, new AbortController().signal, vi.fn());
  expect(blob.size).toBe(offer.size);
  expect(blob.type).toBe('application/pdf');
  expect(api.block.mock.calls.map(call => call[2])).toEqual([0, 1024 * 1024]);
  expect(api.revoke).not.toHaveBeenCalled();
});
it.each(['expiry', 'digest', 'short', 'cancel', 'oversized'])('revokes a failed transfer on %s', async failure => {
  const { api, offer } = transfer();
  const cancel = new AbortController();
  if (failure === 'expiry') offer.expiresAt = '2020-01-01T00:00:00Z';
  if (failure === 'digest') offer.sha256 = current.digest;
  if (failure === 'short') api.block.mockResolvedValue(new Uint8Array(1));
  if (failure === 'oversized') offer.size = 20_000_001;
  await expect(privatePdf(api, report, cancel.signal, () => {
    if (failure === 'cancel') cancel.abort();
  })).rejects.toThrow();
  expect(api.revoke).toHaveBeenCalledWith(reportId, ticket);
});
it('keeps tickets in request bodies and discards bytes when the session changes', async () => {
  let active = true;
  const request = vi.fn(async () => ({ ok: true, headers: { get: () => 'application/octet-stream' },
    arrayBuffer: async () => { active = false; return new ArrayBuffer(8); } }));
  const client = createStudyClient(request, '/api/v1/account', { access_token: 'fixture' }, () => active, vi.fn());
  const api = client.reports(id, { studyVersion: 1, controlEpoch: 1, scopeVersion: 1, scopeReference: 'synthetic:quito-pilot' });
  await expect(api.block(reportId, ticket, 0)).rejects.toThrow(/sesión/);
  const [url, options] = request.mock.calls[0];
  expect(url).toBe('/api/v1/studies/' + id + '/reports/' + reportId + '/download');
  expect(JSON.stringify(options.headers)).not.toContain(ticket);
  expect(JSON.parse(options.body)).toEqual({ ticket, offset: 0 });
  expect(api.active()).toBe(false);
});
