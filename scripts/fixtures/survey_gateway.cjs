// Per-browser in-memory responses for the survey client. No sockets or external credentials.
const assert = require('node:assert/strict');
const { randomUUID, randomBytes } = require('node:crypto');

module.exports = function surveyGateway() {
  const study = { id: randomUUID(), businessIdea: 'Café de prueba', synthetic: true, state: 'Draft',
    createdAt: '2026-12-01T18:00:00Z' };
  const owner = randomUUID();
  const token = randomBytes(32).toString('base64url');
  const root = '/api/v1/studies/' + study.id;
  const surveys = root + '/surveys';
  const revision = { studyVersion: 1, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 };
  const gaps = require('./gap_gateway.cjs')(study.id, owner, revision);
  const reports = require('./report_gateway.cjs')(study.id, owner);
  let draft, state, submission, receipt;
  const result = (json, status = 200) => ({ json, status });

  function participant(path, body) {
    if (state !== 'PUBLISHED' || body.token !== token) return result({}, 404);
    if (path.endsWith('/form')) {
      assert.deepEqual(Object.keys(body), ['token']);
      return result({ title: draft.content.title, version: draft.version, noticeVersion: 'v1',
        prompts: draft.content.questions.map(({ prompt, type, options, mandatory }) => ({ prompt, type, options, mandatory })) });
    }
    assert.deepEqual(Object.keys(body).sort(), ['submission', 'token']);
    const input = body.submission;
    assert.match(input.requestId, /^[a-f0-9-]{36}$/);
    assert.deepEqual(input, { requestId: input.requestId, accepted: true, version: draft.version, noticeVersion: 'v1',
      answers: [{ position: 1, values: ['Café'] }] });
    if (submission) assert.deepEqual(input, submission);
    else {
      submission = input;
      receipt = { id: randomUUID(), recordedAt: new Date().toISOString() };
    }
    return result(receipt);
  }

  return function respond(req) {
    const path = new URL(req.url()).pathname;
    const headers = req.headers();
    const body = req.postData() ? req.postDataJSON() : null;
    if (path.startsWith('/api/v1/public/surveys/')) return participant(path, body);
    if (path.startsWith('/auth/v1/')) return result(path.endsWith('/token') ? {
      access_token: 'synthetic-access', refresh_token: 'synthetic-refresh', expires_in: 3600, token_type: 'bearer',
      user: { id: owner, user_metadata: { full_name: 'Prueba local' } },
    } : {});
    assert.equal(headers.authorization, 'Bearer synthetic-access');
    if (path.startsWith(root + '/reports')) return reports(req, path, body);
    if (req.method() === 'GET') {
      if (path === root + '/analysis/gaps') return gaps(req, body);
      if (path === '/api/v1/audit/access') return result({}, 404);
      if (path === '/api/v1/account') return result({ accountId: owner, roles: ['STUDY_OWNER'] });
      if (path === '/api/v1/studies') return result({ studies: [study], hasMore: false });
      if (path === root + '/geography/scope') return result({ studyId: study.id, activityCode: 'cafeteria',
        synthetic: true, revision, maxRadiusM: 500, center: { latitude: -0.2202, longitude: -78.5123 } });
      if ([root + '/geography/establishments', root + '/evidence/items'].includes(path)) return result({ items: [] });
      if (path === surveys) return result({ items: draft ? [{ ...draft, status: state }] : [] });
      if (draft && path === surveys + '/' + draft.id + '/summary' && receipt) return result({
        version: draft.version, received: 1, excluded: 0,
        questions: [{ position: 1, denominator: 1, missing: 0, options: [
          { option: 'Café', votes: 1, percent: 100 }, { option: 'Té', votes: 0, percent: 0 },
        ] }],
      });
      throw new Error('Unexpected survey read');
    }
    assert.equal(req.method(), 'POST');
    assert.equal(headers['x-study-version'], String(revision.studyVersion));
    assert.equal(headers['x-study-control-epoch'], String(revision.controlEpoch));
    assert.equal(headers['x-study-scope'], revision.scopeReference);
    assert.equal(headers['x-study-scope-version'], String(revision.scopeVersion));
    if (path.startsWith(root + '/analysis/gaps/')) return gaps(req, body);
    if (path === surveys && !draft) {
      state = 'DRAFT';
      draft = { id: randomUUID(), studyId: study.id, version: 1, content: body.content, approval: null };
      return result(draft, 201);
    }
    const item = surveys + '/' + draft.id;
    if (path === item + '/close' && state === 'PUBLISHED') {
      assert.deepEqual(body, {});
      state = 'CLOSED';
      return result({});
    }
    assert.equal(body.version, draft.version);
    if (path === item + '/edit' && state === 'DRAFT') {
      draft = { ...draft, version: draft.version + 1, content: body.content };
      return result(draft);
    }
    if (path === item + '/approve' && state === 'DRAFT' && body.audienceConfirmed === true) {
      state = 'APPROVED';
      draft = { ...draft, approval: { accountId: owner, approvedAt: new Date().toISOString() } };
      return result(draft);
    }
    if (path === item + '/publish' && state === 'APPROVED') {
      assert.equal(body.noticeVersion, 'v1');
      assert.ok(Date.parse(body.closesAt) > Date.parse(body.opensAt));
      state = 'PUBLISHED';
      return result({ token });
    }
    throw new Error('Unexpected survey write');
  };
};
