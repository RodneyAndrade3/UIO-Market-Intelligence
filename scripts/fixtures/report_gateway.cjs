const assert = require('node:assert/strict');
const { createHash, randomBytes, randomUUID } = require('node:crypto');

module.exports = function reportGateway(id, ownerAccountId) {
  const reportId = randomUUID();
  const root = '/api/v1/studies/' + id + '/reports';
  const path = root + '/' + reportId;
  const cut = { snapshotId: randomUUID(), studyVersion: 1, evidenceVersion: 0, cutoff: '2026-12-01T12:30:00Z' };
  const sections = ['BUSINESS', 'GEOGRAPHY', 'COMPETITION', 'PRODUCTS', 'PRICES', 'SUPPLIERS', 'SURVEYS',
    'OPPORTUNITIES', 'RISKS', 'GAPS', 'PRELIMINARY_CONCLUSIONS'].map(topic => ({ topic, findings: [], missing: true }));
  const revisions = [];
  const pdf = Buffer.from('%PDF-1.7 synthetic payload');
  const digest = bytes => createHash('sha256').update(bytes).digest('hex');
  let ticket;
  function save(humanEdits) {
    const version = revisions.length + 1;
    const revisionId = randomUUID();
    const content = { reportId, revisionId, version, study: { id, ownerAccountId, cut }, sections, humanEdits,
      geographicCoverage: 'Quito piloto', geographicCaution: 'No se infiere demanda.', limitations: ['Piloto sintético.'] };
    const current = { version, revisionId, digest: digest(JSON.stringify(content)) };
    const item = { reportId, current, status: 'DRAFT', revision: { content, digest: current.digest, review: null } };
    revisions.push(item);
    return { json: item };
  }
  return function reports(req, url, body) {
    assert.equal(req.headers()['x-study-version'], '1');
    const row = revisions.at(-1);
    if (url === root + '/last') return row ? { json: row } : { status: 404, json: {} };
    if (url === path + '/versions/1') return { json: revisions[0] };
    assert.equal(req.method(), 'POST');
    if (url === root && !row) return save([]);
    if (url === path + '/download' && ticket) {
      assert.deepEqual(body, { ticket, offset: 0 });
      ticket = null;
      return { contentType: 'application/octet-stream', body: pdf };
    }
    assert.deepEqual(body.expected, row.current);
    if (url === path + '/edit') return save(body.notes);
    if (url === path + '/review' && body.confirmed === true) {
      row.status = 'REVIEWED';
      row.revision.review = { approved: row.current, reviewedAt: new Date().toISOString(), reviewerId: ownerAccountId };
      return { json: row };
    }
    if (url === path + '/export' && row.status === 'REVIEWED') {
      ticket = randomBytes(32).toString('base64url');
      return { json: { ticket, size: pdf.length, sha256: digest(pdf), expiresAt: new Date(Date.now() + 300000).toISOString() } };
    }
    throw new Error('Unexpected report request');
  };
};
