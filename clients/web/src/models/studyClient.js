// The bearer and the verified origin stay in this session-scoped adapter.
export function createStudyClient(request, endpoint, session, valid, expire) {
  const base = endpoint.replace(/\/account$/, '/studies');
  const name = session.user?.user_metadata?.full_name || session.user?.user_metadata?.name;
  const displayName = typeof name === 'string' ? name.trim().slice(0, 60) : '';
  const root = id => {
    if (!/^[a-f0-9-]{36}$/i.test(id)) throw new Error('Identificador incorrecto.');
    return '/' + id;
  };

  async function call(path, { body, revision, key, signal } = {}) {
    if (!valid()) throw new Error('La sesión ha cambiado.');
    const headers = { Authorization: 'Bearer ' + session.access_token };
    if (body) headers['Content-Type'] = 'application/json';
    if (key) headers['Idempotency-Key'] = key;
    if (revision) Object.assign(headers, {
      'X-Study-Version': String(revision.studyVersion),
      'X-Study-Control-Epoch': String(revision.controlEpoch),
      'X-Study-Scope': revision.scopeReference,
      'X-Study-Scope-Version': String(revision.scopeVersion),
    });
    const response = await request(base + path, {
      headers, signal, cache: 'no-store', credentials: 'omit', redirect: 'error',
      method: body ? 'POST' : 'GET', body: body && JSON.stringify(body),
    });
    if (!valid()) throw new Error('La sesión ha cambiado.');
    if (response.status === 401) expire();
    if (!response.ok) throw new Error(response.status === 409 ? 'Actualiza el estudio antes de volver a intentarlo.'
      : response.status === 429 ? 'Se alcanzó el límite de consultas de hoy.' : 'No se pudo completar la operación.');
    const result = await response.json();
    if (!valid()) throw new Error('La sesión ha cambiado.');
    return result;
  }

  return {
    displayName,
    async list(offset, signal) {
      const page = await call('?offset=' + offset, { signal });
      if (!Array.isArray(page.studies)) throw new Error('No se pudo consultar la lista de estudios.');
      return page;
    },
    create: (input, key) => call('', { key, body: {
      businessIdea: input.businessIdea, objective: input.objective, proposedAudience: input.proposedAudience,
      geographicReference: 'synthetic:quito-pilot', geographicVersion: 1,
    } }),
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
