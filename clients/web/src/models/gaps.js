export const topicLabels = {
  CUSTOMERS: 'Clientes', COMPETITION: 'Competencia', PRODUCTS: 'Productos', PRICES: 'Precios', SUPPLIERS: 'Proveedores',
};
export const stateLabels = {
  PROPOSED: 'Propuesta', ACCEPTED: 'Aceptada', IN_PROGRESS: 'En curso',
  COMPLETED: 'Completada', DISMISSED: 'Descartada', SUPERSEDED: 'Sustituida',
};

const version = n => Number.isSafeInteger(n) && n > 0;
const text = value => typeof value === 'string' && value.trim().length > 0;
const uuid = value => typeof value === 'string' && /^[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}$/i.test(value);
const reference = value => uuid(value?.id) && version(value.version);
const strings = list => Array.isArray(list) && list.every(text);
const topic = value => Object.hasOwn(topicLabels, value);
const state = value => Object.hasOwn(stateLabels, value);
const matches = (row, ref) => row.evidence.id === ref.id && row.evidence.version === ref.version;
function check(condition) {
  if (!condition) throw new Error('No se pudo verificar la versión del análisis. Actualiza el estudio.');
}

function validateSuggestion(content) {
  const recruitment = content?.recruitment;
  check(text(content?.title) && text(recruitment?.audience) && text(recruitment.method) &&
    text(recruitment.samplingRationale) && recruitment.responseTarget == null &&
    Array.isArray(content.questions) && content.questions.length > 0 && content.questions.length <= 20 &&
    content.questions.every(q => text(q?.prompt) && text(q.purpose) && text(q.rationale) &&
      ['TEXT', 'SINGLE_CHOICE', 'MULTIPLE_CHOICE'].includes(q.type) && typeof q.mandatory === 'boolean' &&
      strings(q.options) && (q.type === 'TEXT' ? !q.options.length : q.options.length >= 2)));
}

export function verifiedGaps(data, studyId, studyVersion, expected) {
  const plan = data?.plan;
  const { key, context, observations } = plan?.cut ?? {};
  check(key?.studyId === studyId && version(key.studyVersion) && key.studyVersion === studyVersion &&
    Number.isSafeInteger(key.evidenceVersion) && key.evidenceVersion >= 0 &&
    version(plan.revision) && typeof plan.superseded === 'boolean' &&
    context?.coverage === 'SYNTHETIC' && context.activity === 'cafeteria' && text(context.area) && text(context.objective) &&
    Array.isArray(observations) && Array.isArray(plan.recommendations));
  if (expected) check(key.evidenceVersion === expected.evidenceVersion);
  const seen = new Set();
  for (const row of observations) {
    check(row?.studyId === studyId && reference(row.evidence) && reference(row.source) && !seen.has(row.evidence.id) &&
      row.accepted === true && typeof row.conflicting === 'boolean' && topic(row.topic) && text(row.sourceRights) &&
      text(row.observedOn) && (row.limitation == null || text(row.limitation)) &&
      (row.topic !== 'CUSTOMERS' || text(row.limitation)));
    seen.add(row.evidence.id);
    if (row.topic === 'PRICES') {
      const p = row.price;
      check(p && (p.amount == null ? text(p.unknownReason) :
        Number.isFinite(p.amount) && p.amount >= 0 && p.unknownReason == null));
    } else check(row.price == null);
  }
  const topics = new Set();
  for (const rec of plan.recommendations) {
    const gap = rec?.gap;
    check(topic(gap?.topic) && !topics.has(gap.topic) && state(rec.state) && text(rec.action) &&
      ['HIGH', 'MEDIUM'].includes(gap.priority) && text(gap.action) && text(gap.reason) && text(gap.consequence) &&
      text(gap.suggestedSource) && strings(gap.audienceHypotheses) && Array.isArray(gap.relatedEvidence) &&
      gap.relatedEvidence.every(ref => reference(ref) && observations.some(row => row.topic === gap.topic && matches(row, ref))) &&
      Array.isArray(rec.decisions) && rec.decisions.every(d => state(d?.state) && text(d.at) &&
        (d.action == null || text(d.action)) && (d.outcome == null || text(d.outcome)) &&
        (d.evidence == null || reference(d.evidence))));
    topics.add(gap.topic);
  }
  if (data.suggestedSurvey != null) {
    check(!plan.superseded && plan.recommendations.some(rec => rec.gap.topic === 'CUSTOMERS' &&
      ['ACCEPTED', 'IN_PROGRESS'].includes(rec.state)));
    validateSuggestion(data.suggestedSurvey);
  }
  return data;
}

export function relatedRows(plan, item) {
  return plan.cut.observations.filter(row => row.topic === item.gap.topic &&
    item.gap.relatedEvidence.some(ref => matches(row, ref)));
}

export function eligibleRows(plan, item) {
  return plan.cut.observations.filter(row => row.topic === item.gap.topic &&
    !row.conflicting && (row.topic !== 'PRICES' || row.price.amount != null));
}

export function gapDecision(plan, item, action, note = '', evidenceId = '') {
  const { studyVersion, evidenceVersion } = plan.cut.key;
  const allowed = { PROPOSED: ['EDIT', 'ACCEPT', 'DISMISS'], ACCEPTED: ['START'], IN_PROGRESS: ['COMPLETE'] };
  check(!plan.superseded && plan.recommendations.includes(item) && allowed[item.state]?.includes(action));
  const command = { studyVersion, evidenceVersion, expectedRevision: plan.revision, topic: item.gap.topic, action };
  if (action === 'COMPLETE' && evidenceId) {
    const match = eligibleRows(plan, item).find(row => row.evidence.id === evidenceId);
    check(match);
    command.evidenceId = evidenceId;
    command.evidenceRevision = match.evidence.version;
  }
  if (['EDIT', 'COMPLETE'].includes(action)) {
    if (note.trim()) command.text = note.trim();
    if (!command.text && !command.evidenceId) throw new Error(action === 'EDIT'
      ? 'Escribe la acción que propones.' : 'Describe el resultado o selecciona una evidencia.');
  }
  return command;
}
