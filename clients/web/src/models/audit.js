const uuid = value => typeof value === 'string' && /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/.test(value);
const fields = ['eventId', 'actorId', 'action', 'resourceKind', 'resourceId', 'environment', 'result', 'occurredAt', 'correlationId'];
export const actions = { CREATE: 'Creación', READ: 'Consulta', UPDATE: 'Actualización', EXPORT: 'Exportación',
  RESTRICT: 'Restricción', SUPPRESS: 'Supresión', RESTORE: 'Restauración', PROVIDER_CALL: 'Consulta a proveedor',
  MODEL_CALL: 'Consulta a modelo' };
export const kinds = { STUDY: 'Estudio', EVIDENCE: 'Evidencia', SURVEY: 'Encuesta', REPORT: 'Informe', BACKUP: 'Respaldo' };
export const outcomes = { SUCCESS: 'Correcto', DENIED: 'Denegado', FAILED: 'Fallido' };

function validate(data, eventId, environment) {
  const time = data?.occurredAt;
  if (data?.eventId !== eventId || !uuid(data.actorId) || !uuid(data.resourceId) || !uuid(data.correlationId)
    || !['LOCAL', 'QA'].includes(environment) || data.environment !== environment
    || Object.keys(data).length !== fields.length
    || !fields.every(field => Object.hasOwn(data, field) && typeof data[field] === 'string')
    || !Object.hasOwn(actions, data.action) || !Object.hasOwn(kinds, data.resourceKind) || !Object.hasOwn(outcomes, data.result)
    || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,9})?Z$/.test(time)
    || !Number.isFinite(Date.parse(time)) || new Date(time).toISOString().slice(0, 19) !== time.slice(0, 19)) {
    throw new Error('No se pudo verificar el evento.');
  }
  return data;
}

export function auditClient(request, endpoint, session, valid, expire) {
  const environment = import.meta.env.VITE_AUDIT_ENVIRONMENT ?? 'LOCAL';
  const base = endpoint.replace(/\/account$/, '/audit');
  async function read(path, signal) {
    if (!valid() || signal?.aborted) return null;
    const response = await request(base + path, {
      method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error', referrerPolicy: 'no-referrer',
      headers: { Authorization: 'Bearer ' + session.access_token }, signal,
    });
    if (!valid() || signal?.aborted) return null;
    if (response.status === 401) expire();
    if (response.status === 404 || response.status === 403 || response.status === 401) return null;
    if (response.status !== 200) throw new Error('Servicio no disponible.');
    const data = await response.json();
    return valid() && !signal?.aborted ? data : null;
  }
  async function available(signal) {
    const value = await read('/access', signal);
    return value?.available === true && Object.keys(value).length === 1;
  }
  return {
    available,
    async lookup(eventId, signal) {
      if (!uuid(eventId)) return { invalid: true };
      if (!await available(signal)) return { denied: true };
      const value = await read('/events/' + eventId, signal);
      if (!value) return { missing: true };
      return { fact: validate(value, eventId, environment) };
    },
  };
}
