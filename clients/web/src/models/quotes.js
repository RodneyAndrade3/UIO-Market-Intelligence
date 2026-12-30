const labels = { name: 'Nombre del proveedor', input: 'Insumo', location: 'Ubicación', coverage: 'Cobertura',
  reference: 'Fuente', license: 'Permiso o licencia', attribution: 'Atribución', approvalReference: 'Autorización' };
export const kinds = { PUBLISHED_OFFER: 'Oferta publicada', CONFIRMED_QUOTE: 'Cotización confirmada', QUOTE_NEEDED: 'Por cotizar' };
export const clean = s => s.trim().replace(/\s+/g, ' ').toLowerCase();
export const money = (n, currency = 'USD') => !Number.isFinite(n) || !/^[A-Z]{3}$/.test(currency)
  ? '—' : new Intl.NumberFormat('es-EC',
    { style: 'currency', currency, maximumFractionDigits: 6 }).format(n);

export function decimal(value) {
  const text = value.trim();
  return /^\d{1,9}([.,]\d{1,6})?$/.test(text) ? Number(text.replace(',', '.')) : NaN;
}

export function proposal(form, today) {
  const v = Object.fromEntries(Object.entries(form).map(([key, value]) => [key, value.trim()]));
  for (const [key, label] of Object.entries(labels)) if (!v[key]) throw new Error('Completa el campo «' + label + '».');
  const minimumQuantity = decimal(v.minimumQuantity);
  const amount = v.amount ? decimal(v.amount) : null;
  if (!(minimumQuantity > 0) || Number.isNaN(amount)) throw new Error('Revisa el pedido mínimo y el precio unitario.');
  if (!v.observedOn || v.observedOn > today || (v.validThrough && v.validThrough < v.observedOn)) {
    throw new Error('Revisa la fecha de observación y la vigencia.');
  }
  if (amount === null && !v.unknownReason) throw new Error('Explica por qué falta el precio.');
  const uuid = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}';
  if (v.contactReference && !new RegExp('^contact:' + uuid + '$').test(v.contactReference)) {
    throw new Error('Usa una referencia contact:UUID en minúsculas. Evita datos personales.');
  }
  if (v.confirmationReference && (!v.validThrough || amount == null || !new RegExp('^quote:' + uuid + '$').test(v.confirmationReference))) {
    throw new Error('Una cotización confirmada requiere precio, vigencia y una referencia quote:UUID en minúsculas.');
  }
  if (v.expires && !(Date.parse(v.expires) > Date.now())) throw new Error('El permiso ya venció.');
  const { name, input, location, coverage, unit, observedOn, reference, license, attribution, approvalReference } = v;
  return {
    supplier: { name, input, location, coverage, unit, minimumQuantity, amount, currency: 'USD',
      delivery: v.delivery || null, conditions: v.conditions || null, contactReference: v.contactReference || null,
      confirmationReference: v.confirmationReference || null, validThrough: v.validThrough || null,
      unknownReason: amount === null ? v.unknownReason : null },
    source: {
      details: { method: 'MANUAL', observedOn, acquiredOn: today, reference, license, attribution, coverage },
      rights: { storage: true, display: true, redistribution: true, modelUse: false, revoked: false,
        approvalReference, validUntil: v.expires ? new Date(v.expires).toISOString() : null },
    },
  };
}

export function restriction(q) {
  if (q.amount == null) return q.unknownReason || 'Por cotizar';
  if (q.expired) return 'Vencida';
  if (q.verification !== 'VERIFIED') return 'Revisión pendiente';
  if (!q.validThrough) return 'Sin vigencia';
  if (q.expired !== false || !Number.isFinite(q.amount) || q.amount < 0 || !(q.minimumQuantity > 0)) return 'Datos incompletos';
  if (q.currency !== 'USD') return 'Simulación solo en USD';
  return q.warning || '';
}

export function cost(quote, consumption, price, stats) {
  const used = decimal(consumption);
  if (!quote || restriction(quote) || !(used > 0)) return null;
  const perServing = used * quote.amount;
  const retail = stats?.currency === 'USD' && stats.n >= 2 && Number.isFinite(stats.median) &&
    price?.productId === stats.productId && price.unit === stats.unit ? stats.median * price.quantity : null;
  return { minimum: quote.minimumQuantity * quote.amount, perServing, retail };
}

// MS-06 compares the newest observation per business and exact set of terms.
// Its averages have no membership IDs. Keep them separate from individual offers.
function markRevisions(rows) {
  const latest = new Map();
  for (const q of rows) {
    const key = JSON.stringify([q.supplierId, clean(q.input), q.coverage, q.kind, q.unit, q.minimumQuantity,
      q.currency, q.delivery, q.conditions]);
    const prior = latest.get(key);
    if (!prior || prior.date < q.observedOn) latest.set(key, { date: q.observedOn, newest: [q] });
    else if (prior.date === q.observedOn) prior.newest.push(q);
  }
  const current = new Set();
  for (const { newest } of latest.values()) {
    const conflict = newest.some(q => q.amount !== newest[0].amount || q.validThrough !== newest[0].validThrough);
    for (const q of newest) {
      current.add(q);
      if (conflict) q.warning = 'Datos contradictorios para esta fecha';
    }
  }
  for (const q of rows) if (!current.has(q)) q.warning = 'Hay una observación más reciente';
}

export async function loadMarket(client, id, signal) {
  const first = await client.suppliers(id, 0, signal);
  const { comparisons, total } = first;
  if (first.studyId !== id || first.offset !== 0 || !Number.isInteger(total) || total < 0 || total > 100 ||
      !Array.isArray(comparisons)) throw new Error('Respuesta de proveedores incompleta.');
  const rows = [...first.suppliers];
  if (rows.length < total) {
    const second = await client.suppliers(id, rows.length, signal);
    if (second.studyId !== id || second.offset !== rows.length || total !== second.total ||
        JSON.stringify(comparisons) !== JSON.stringify(second.comparisons)) {
      throw new Error('Los datos cambiaron. Actualiza las ofertas.');
    }
    rows.push(...second.suppliers);
  }
  if (rows.length !== total || new Set(rows.map(row => row.supplierId)).size !== total) throw new Error('Lista incompleta.');
  const quotes = rows.flatMap(row => row.quotes.map(q => ({ ...q, supplierId: row.supplierId })));
  if (new Set(quotes.map(q => q.evidenceId)).size !== quotes.length ||
      quotes.some(q => !q.supplierId || !q.evidenceId || !q.input || !q.observedOn || !q.name) ||
      comparisons.some(({ terms, count, average }) => !terms?.input || !terms.unit || !terms.currency ||
        !Number.isInteger(count) || count < 1 || count > total || !Number.isFinite(average))) {
    throw new Error('Datos comerciales incompletos.');
  }
  markRevisions(quotes);
  return { quotes, total, comparisons };
}
