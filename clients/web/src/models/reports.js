import { androidPdf } from './androidPdf.js';

export const topics = {
  BUSINESS: 'Negocio', GEOGRAPHY: 'Geografía', COMPETITION: 'Competencia', PRODUCTS: 'Productos',
  PRICES: 'Precios', SUPPLIERS: 'Proveedores', SURVEYS: 'Resultados de encuestas', OPPORTUNITIES: 'Oportunidades',
  RISKS: 'Riesgos', GAPS: 'Brechas de información', PRELIMINARY_CONCLUSIONS: 'Conclusiones preliminares',
};
export const kinds = { OBSERVATION: 'Observación', INTERPRETATION: 'Interpretación',
  AUDIENCE_HYPOTHESIS: 'Hipótesis de público', SURVEY_RESULT: 'Resultado de encuesta',
  MISSING_COMMERCIAL_VALUE: 'Valor comercial desconocido', CONFLICT: 'Datos en conflicto' };
const uuid = s => typeof s === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(s);
const text = s => typeof s === 'string' && s.trim().length > 0;
const digest = s => typeof s === 'string' && /^[a-f0-9]{64}$/.test(s);
const positive = n => Number.isSafeInteger(n) && n > 0;
const exact = (a, b) => a?.revisionId === b.revisionId && a?.version === b.version && a?.digest === b.digest;

function check(ok) {
  if (!ok) throw new Error('No se pudo verificar la revisión del informe.');
}

export function verifiedReport(data, studyId, studyVersion, requestedId, requestedVersion) {
  const { reportId, current, revision, status } = data ?? {};
  const content = revision?.content;
  const study = content?.study;
  const cut = study?.cut;
  check(uuid(reportId) && reportId === content?.reportId && (!requestedId || requestedId === reportId)
    && uuid(current?.revisionId) && current.revisionId === content.revisionId && positive(current.version)
    && (!requestedVersion || requestedVersion === current.version) && current.version === content.version
    && digest(current.digest) && current.digest === revision.digest && Object.keys(current).length === 3
    && study?.id === studyId && uuid(study.ownerAccountId) && uuid(cut?.snapshotId)
    && cut.studyVersion === studyVersion && Number.isSafeInteger(cut.evidenceVersion) && cut.evidenceVersion >= 0
    && Number.isFinite(Date.parse(cut.cutoff)) && text(content.geographicCoverage) && text(content.geographicCaution)
    && Array.isArray(content.limitations) && content.limitations.every(text));
  check(status === 'DRAFT' ? revision.review === null : status === 'REVIEWED' &&
    exact(revision.review?.approved, current) && revision.review.reviewerId === study.ownerAccountId &&
    Number.isFinite(Date.parse(revision.review.reviewedAt)));
  check(Array.isArray(content.sections) && content.sections.length === Object.keys(topics).length &&
    new Set(content.sections.map(s => s?.topic)).size === content.sections.length);
  for (const section of content.sections) {
    check(Object.hasOwn(topics, section?.topic) && Array.isArray(section.findings) &&
      section.missing === (section.findings.length === 0));
    for (const row of section.findings) {
      const source = row?.source;
      check(Object.hasOwn(kinds, row?.kind) && text(row.text) && text(source?.reference) &&
        text(source.version) && text(source.rights) && Number.isFinite(Date.parse(source.observedOn))
        && (row.kind === 'SURVEY_RESULT') === (section.topic === 'SURVEYS')
        && (row.kind === 'SURVEY_RESULT' ? positive(row.sample?.size) && text(row.sample.limitations) : row.sample == null));
    }
  }
  check(Array.isArray(content.humanEdits) && content.humanEdits.length <= 100 &&
    content.humanEdits.every(note => Object.hasOwn(topics, note?.topic) && text(note.text) && note.text.length <= 2048));
  return data;
}

export async function privatePdf(api, report, signal, progress) {
  check(report.status === 'REVIEWED' && exact(report.revision.review?.approved, report.current));
  const { reportId } = report;
  const offer = await api.issue(report);
  const token = offer?.ticket;
  check(typeof token === 'string' && /^[A-Za-z0-9_-]{43}$/.test(token));
  let done = false;
  try {
    const expires = Date.parse(offer.expiresAt);
    check(positive(offer.size) && offer.size <= 20_000_000 && digest(offer.sha256) && Number.isFinite(expires));
    const bytes = new Uint8Array(offer.size);
    for (let offset = 0; offset < bytes.length;) {
      signal.throwIfAborted();
      check(expires > Date.now());
      const block = new Uint8Array(await api.block(reportId, token, offset, signal));
      check(block.length === Math.min(1024 * 1024, bytes.length - offset));
      bytes.set(block, offset);
      offset += block.length;
      progress(Math.floor(100 * offset / bytes.length));
    }
    const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes));
    signal.throwIfAborted();
    check(Array.from(hash, byte => byte.toString(16).padStart(2, '0')).join('') === offer.sha256
      && new TextDecoder().decode(bytes.subarray(0, 5)) === '%PDF-');
    done = true;
    return new Blob([bytes], { type: 'application/pdf' });
  } finally {
    if (!done) await api.revoke(reportId, token).catch(() => {});
  }
}

export async function savePdf(blob, version) {
  const saved = await androidPdf(blob);
  if (saved !== null) return saved;
  const link = document.createElement('a');
  const url = URL.createObjectURL(blob);
  try {
    link.href = url;
    link.download = 'informe-privado-v' + version + '.pdf';
    link.rel = 'noreferrer';
    link.click();
    return true;
  } finally { setTimeout(() => URL.revokeObjectURL(url), 1000); }
}
