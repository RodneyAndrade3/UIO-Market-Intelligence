import { auditClient } from './audit.js';
import { inQuito } from './location.js';

// The bearer and the verified origin stay in this session-scoped adapter.
export function createStudyClient(request, endpoint, session, valid, expire) {
  const base = endpoint.replace(/\/account$/, '/studies');
  const name = session.user?.user_metadata?.full_name || session.user?.user_metadata?.name;
  const displayName = typeof name === 'string' ? name.trim().slice(0, 60) : '';
  const root = id => {
    if (!/^[a-f0-9-]{36}$/i.test(id)) throw new Error('Identificador incorrecto.');
    return '/' + id;
  };

  async function call(path, { body, revision, key, signal, method, binary } = {}) {
    if (!valid()) throw new Error('La sesión ha cambiado.');
    const headers = { Authorization: 'Bearer ' + session.access_token };
    if (body) headers['Content-Type'] = typeof body === 'string' ? 'text/csv' : 'application/json';
    if (key) headers['Idempotency-Key'] = key;
    if (revision) Object.assign(headers, {
      'X-Study-Version': String(revision.studyVersion),
      'X-Study-Control-Epoch': String(revision.controlEpoch),
      'X-Study-Scope': revision.scopeReference,
      'X-Study-Scope-Version': String(revision.scopeVersion),
    });
    const response = await request(base + path, {
      headers, signal, cache: 'no-store', credentials: 'omit', redirect: 'error',
      method: method || (body ? 'POST' : 'GET'), body: typeof body === 'string' ? body : body && JSON.stringify(body),
    });
    if (!valid()) throw new Error('La sesión ha cambiado.');
    if (response.status === 401) expire();
    if (!response.ok && path.includes('/reports')) throw new Error({
      400: 'Revisa las notas y la versión del informe.',
      404: 'No hay un informe disponible para este corte. Verifica el acceso y actualiza el análisis de brechas.',
      409: 'Cambió la revisión o el análisis. Consulta la versión vigente antes de continuar.',
      413: 'Reduce la cantidad de notas o su extensión.',
      429: 'Hay demasiadas descargas pendientes. Espera unos minutos y vuelve a intentar.',
    }[response.status] || 'No se pudo confirmar la operación. Consulta el informe antes de reintentar.');
    if (!response.ok && path.includes('/analysis/gaps')) throw new Error({
      400: 'Revisa la decisión y los datos de la acción.',
      404: 'El análisis no está disponible para este estudio.',
      409: 'El estudio, las evidencias o la decisión cambiaron. Actualiza el análisis.',
      413: 'El texto de la decisión es demasiado largo.',
      429: 'Se alcanzó el límite de consultas. Espera antes de volver a intentar.',
    }[response.status] || 'No se pudo confirmar el análisis. Actualízalo antes de continuar.');
    if (!response.ok && path.includes('/surveys')) throw new Error({
      400: 'Revisa los datos de la encuesta.',
      404: 'Las encuestas no están disponibles para este estudio.',
      413: 'El formulario es demasiado largo. Reduce el texto o las opciones.',
      409: 'Actualiza las encuestas y revisa el estado, la versión y el límite de cinco encuestas.',
      429: 'Se alcanzó un límite de encuestas o solicitudes. Actualiza la lista antes de continuar.',
      503: 'El servicio de encuestas no está disponible. Actualiza la lista en unos minutos.',
    }[response.status] || 'No se pudo confirmar la operación. Actualiza las encuestas antes de continuar.');
    if (!response.ok) throw new Error(response.status === 409 ? 'Actualiza el estudio antes de volver a intentarlo.'
      : response.status === 429 ? 'Se alcanzó el límite de consultas de hoy.' : 'No se pudo completar la operación.');
    if (response.status === 204 && path.endsWith('/revoke')) return;
    if (binary && response.headers.get('content-type')?.split(';')[0] !== 'application/octet-stream') {
      throw new Error('La descarga no se pudo verificar.');
    }
    const result = binary ? await response.arrayBuffer() : await response.json();
    if (!valid()) throw new Error('La sesión ha cambiado.');
    return result;
  }

  const ownerLocations = import.meta.env.VITE_OWNER_LOCATIONS === 'true';
  return {
    displayName, ownerLocations,
    audit: auditClient(request, endpoint, session, valid, expire),
    suppliers: (id, offset, signal) => call(root(id) + '/suppliers?limit=50&offset=' + offset, { signal }),
    async publishSupplier(id, scope, attempt) {
      const { publish } = await import('./publication.js');
      return publish(call, root(id), scope.revision, { ...attempt, rows: [attempt.supplier] });
    },
    async publishPrices(id, scope, attempt) {
      const { publish } = await import('./publication.js');
      return publish(call, root(id), scope.revision, attempt);
    },
    prices: (id, page, signal) => call(root(id) + '/prices?size=50&page=' + page, { signal }),
    compare: (id, product, page, signal) => call(root(id) + '/prices/compare?' + new URLSearchParams({
      productId: product.productId, unit: product.unit, currency: 'USD', size: 50, page,
    }), { signal }),
    reports: (id, revision) => {
      const path = root(id) + '/reports';
      const post = (route, body, signal, binary) => call(path + route, { revision, body, signal, binary });
      return {
        active: valid,
        create: () => post('', {}),
        last: () => call(path + '/last', { revision }),
        read: (report, version) => call(path + root(report) + '/versions/' + version, { revision }),
        edit: ({ reportId, current }, notes) => post(root(reportId) + '/edit', { expected: current, notes }),
        review: ({ reportId, current }) => post(root(reportId) + '/review', { expected: current, confirmed: true }),
        issue: ({ reportId, current }) => post(root(reportId) + '/export', { expected: current }),
        block: (report, ticket, offset, signal) => post(root(report) + '/download', { ticket, offset }, signal, true),
        revoke: (report, ticket) => post(root(report) + '/revoke', { ticket }),
      };
    },
    gaps: (id, revision) => {
      const path = root(id) + '/analysis/gaps';
      return {
        assess: () => call(path + '/assess', { revision, body: {} }),
        read: ({ studyVersion, evidenceVersion }, signal) =>
          call(path + '?' + new URLSearchParams({ studyVersion, evidenceVersion }), { signal }),
        decide: body => call(path + '/decisions', { revision, body }),
      };
    },
    surveys: (id, revision) => {
      const path = root(id) + '/surveys';
      const post = (route, body) => call(path + route, { revision, body });
      // Only LIST carries the publication state. A successful draft mutation
      // returns a Revision whose approval records whether it is still editable.
      const mutateDraft = async (route, body) => {
        const row = await post(route, body);
        return { ...row, status: row.approval ? 'APPROVED' : 'DRAFT' };
      };
      return {
        list: signal => call(path, { signal }),
        create: content => mutateDraft('', { content }),
        edit: ({ id, version }, content) => mutateDraft(root(id) + '/edit', { version, content }),
        approve: ({ id, version }) => mutateDraft(root(id) + '/approve', { version, audienceConfirmed: true }),
        publish: ({ id, version }, closesAt) => post(root(id) + '/publish',
          { version, opensAt: new Date().toISOString(), closesAt, noticeVersion: 'v1' }),
        close: id => post(root(id) + '/close', {}),
        revoke: id => post(root(id) + '/revoke', {}),
        summary: (id, signal) => call(path + root(id) + '/summary', { signal }),
      };
    },
    async list(offset, signal) {
      const page = await call('?offset=' + offset, { signal });
      if (!Array.isArray(page.studies)) throw new Error('No se pudo consultar la lista de estudios.');
      return page;
    },
    async create({ businessIdea, objective, proposedAudience, location }, key) {
      const body = { businessIdea, objective, proposedAudience, geographicVersion: 1 };
      if (location !== undefined) {
        if (!ownerLocations) throw new Error('La selección de ubicación no está habilitada.');
        if (!location || !inQuito(location) || !Number.isInteger(location.radiusM)
            || location.radiusM < 100 || location.radiusM > 3000) throw new Error('Ubicación o radio fuera de rango.');
        const { latitude, longitude, radiusM } = location;
        body.geographicReference = 'owner:quito';
        body.location = { latitude, longitude, radiusM };
      } else {
        if (ownerLocations) throw new Error('Elige una ubicaci�n para crear el estudio.');
        body.geographicReference = 'synthetic:quito-pilot';
      }
      return call('', { key, body });
    },
    async summary(id, signal) {
      const path = root(id);
      const [scope, locations, evidence] = await Promise.all(
        ['/geography/scope', '/geography/establishments', '/evidence/items']
          .map(route => call(path + route, { signal }).catch(() => null)));
      return { scope, locations, evidence };
    },
    discover: (id, scope, key) => call(root(id) + '/geography/discoveries', {
      key, revision: scope.revision,
      body: { center: scope.center, activityCode: scope.activityCode, radiusM: scope.maxRadiusM },
    }),
    places: id => call(root(id) + '/geography/establishments'),
    place: (id, item, signal) => call(root(id) + '/geography/establishments' + root(item.id), { signal }),
    addPlace: (id, scope, { name, position, sourceReference }, key) => call(root(id) + '/geography/establishments', {
      key, revision: scope.revision, body: { name, position, activityCode: scope.activityCode, sourceReference },
    }),
    evidence: (id, item, signal) => call(root(id) + '/evidence/items' + root(item.id), { signal }),
    review(id, scope, item, accept, reason, key) {
      const place = Boolean(item.decision);
      const route = place ? '/geography/establishments' + root(item.id) + '/reviews'
        : '/evidence/items' + root(item.id) + '/review';
      const decision = place ? (accept ? 'ACCEPTED' : 'REJECTED') : (accept ? 'VERIFY' : 'DISCARD');
      return call(root(id) + route, {
        revision: scope.revision, key: place ? key : undefined,
        body: { expectedVersion: item.version, reason, decision },
      });
    },
  };
}

export function dashboardData(summary) {
  const { locations, evidence, scope } = summary;
  const places = locations?.items;
  const prices = evidence?.items?.filter(row => row.type === 'PRICE');
  const suppliers = evidence?.items?.filter(row => row.type === 'SUPPLIER');
  const tasks = [
    ['store', 'Validar', 'local', 'locales', places],
    ['tag', 'Revisar', 'precio', 'precios', prices],
    ['truck', 'Revisar', 'cotización', 'cotizaciones', suppliers],
  ].flatMap(([icon, action, one, many, list]) => {
    const items = list?.filter(row => (row.decision ?? row.review) === 'PENDING');
    if (!items?.length) return [];
    return [{ icon, items, label: [action, items.length, items.length === 1 ? one : many].join(' ') }];
  });
  return {
    tasks, places, scope, partial: !scope || !places || !prices,
    truncated: locations?.truncated || evidence?.truncated,
    metrics: [[places?.length, 'Competidores'], [prices?.length, 'Precios'], [suppliers?.length, 'Proveedores']],
  };
}
