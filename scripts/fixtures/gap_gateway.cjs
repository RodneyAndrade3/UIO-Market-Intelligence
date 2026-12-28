// Synthetic MS-01 responses for the owner browser flow. Service runs use the same assertions.
const assert = require('node:assert/strict');

module.exports = function gapGateway(studyId, owner, revision) {
  const path = '/api/v1/studies/' + studyId + '/analysis/gaps';
  const cut = {
    key: { studyId, studyVersion: revision.studyVersion, evidenceVersion: 0 },
    context: { objective: 'Conocer las preferencias', focus: null, activity: 'cafeteria',
      area: 'Quito piloto 500 m', coverage: 'SYNTHETIC' },
    observations: [],
  };
  const action = 'Revisar preferencias de compra';
  const item = { state: 'PROPOSED', decisions: [], action, gap: { action, topic: 'CUSTOMERS', priority: 'HIGH',
    reason: 'No accepted observations for this topic.', consequence: 'Falta confirmar la demanda.',
    suggestedSource: 'Encuesta voluntaria', audienceHypotheses: ['Local residents'], relatedEvidence: [] } };
  const plan = { cut, revision: 1, superseded: false, recommendations: [item] };
  const suggestion = { title: 'Hábitos de consumo en cafeterías',
    recruitment: { audience: 'Personas adultas', method: 'Convocatoria voluntaria', responseTarget: null,
      samplingRationale: 'La muestra no representa a toda la población.' },
    questions: [
      { prompt: '¿Cuántas veces?', purpose: 'Frecuencia', rationale: 'Admitir cero', type: 'SINGLE_CHOICE',
        options: ['Ninguna', 'Una'], mandatory: false },
      { prompt: '¿Qué factores?', purpose: 'Preferencias', rationale: 'Evitar sesgo', type: 'TEXT', options: [], mandatory: false },
    ] };
  return function respond(request, body) {
    const url = new URL(request.url());
    if (request.method() === 'GET') {
      assert.equal(url.pathname, path);
      assert.equal(url.search, '?studyVersion=1&evidenceVersion=0');
    } else if (url.pathname === path + '/assess') {
      assert.deepEqual(body, {});
    } else {
      assert.equal(url.pathname, path + '/decisions');
      assert.equal(body.expectedRevision, plan.revision);
      assert.equal(body.topic, 'CUSTOMERS');
      assert.equal(body.studyVersion, 1);
      assert.equal(body.evidenceVersion, 0);
      const [from, to] = { EDIT: ['PROPOSED', 'PROPOSED'], ACCEPT: ['PROPOSED', 'ACCEPTED'],
        START: ['ACCEPTED', 'IN_PROGRESS'], COMPLETE: ['IN_PROGRESS', 'COMPLETED'] }[body.action];
      assert.equal(item.state, from);
      if (body.action === 'EDIT') item.action = body.text;
      item.decisions.push({ owner, state: to, at: new Date().toISOString(), action: body.action === 'EDIT' ? body.text : null,
        outcome: body.action === 'COMPLETE' ? body.text : null, evidence: null });
      item.state = to;
      plan.revision++;
    }
    return { status: 200, json: { plan,
      suggestedSurvey: ['ACCEPTED', 'IN_PROGRESS'].includes(item.state) ? suggestion : undefined } };
  };
};
