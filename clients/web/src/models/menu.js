import { catalogCircuit } from './catalogCircuit.js';
import Papa from 'papaparse';

export const units = ['unit', 'ml', 'l', 'g', 'kg'];
export const taxes = ['UNKNOWN', 'INCLUDED', 'EXCLUDED'];
export const today = () => new Date(Date.now() - 5 * 3600000).toISOString().slice(0, 10); // Quito
export const blank = () => ({ product: '', presentation: 'Porción', quantity: '1', unit: 'unit',
  amount: '', unknownReason: '', taxStatus: 'UNKNOWN', promotion: false });

export function parseMenu(text) {
  const rows = [];
  for (const line of text.split(/\r?\n/)) {
    const match = /^(.{1,120}?)\s*(?:USD\s*|\$\s*|\s)(\d{1,5}(?:[.,]\d{1,2})?)\s*(?:USD|\$)?$/i.exec(line.trim());
    if (!match || !/\p{L}/u.test(match[1]) || !/USD|\$|[.,]\d{1,2}\s*$/i.test(line)) continue;
    const product = match[1].replace(/[\s.·–:-]+$/, '');
    if (!product || /\$|\d[.,]\d{2}\b/.test(product)) continue;
    const portion = /\s+(\d+(?:[.,]\d+)?)\s*(ml|l|kg|g)$/i.exec(product);
    rows.push({ ...blank(), product: portion ? product.slice(0, portion.index) : product,
      ...(portion && { presentation: portion[0].trim(), quantity: portion[1].replace(',', '.'), unit: portion[2].toLowerCase() }),
      amount: match[2].replace(',', '.') });
  }
  if (!rows.length) throw new Error('No encontré productos con un precio claro. Prueba con una foto más nítida o regístralos a mano.');
  return bounded(rows);
}

function bounded(rows) {
  if (!rows.length || rows.length > 50) throw new Error('Revisa de 1 a 50 productos por vez. Divide el menú en secciones.');
  return rows;
}

const columns = ['product', 'presentation', 'quantity', 'unit', 'currency', 'amount', 'unknownReason',
  'establishmentId', 'promotion', 'taxStatus'];

export function csvPrices(text, id) {
  const { data, errors, meta } = Papa.parse(text, { header: true, skipEmptyLines: 'greedy', delimiter: ',',
    transform: value => value.trim() });
  if (errors.length || meta.fields.join(',') !== columns.join(',')) throw new Error('Revisa las columnas y comas del CSV. Usa la plantilla.');
  return bounded(data).map((row, index) => {
    if (row.amount && row.unknownReason) throw new Error('Revisa el precio y el motivo en la fila ' + (index + 2) + '.');
    if (row.currency !== 'USD' || (row.establishmentId && row.establishmentId !== id)
      || !units.includes(row.unit) || !taxes.includes(row.taxStatus) || !['true','false'].includes(row.promotion)) {
      throw new Error('Revisa local, USD, unidad, promoción e impuestos en la fila ' + (index + 2) + '.');
    }
    return { ...row, promotion: row.promotion === 'true' };
  });
}

export function serialize(rows) {
  return Papa.unparse({ fields: columns, data: rows.map(row => columns.map(key => row[key])) }, { newline: '\n' }) + '\n';
}

export function validated(rows, establishmentId) {
  return bounded(rows).map((row, i) => {
    const decimal = value => /^\d{1,9}([.,]\d{1,6})?$/.test(value) ? Number(value.replace(',', '.')) : NaN;
    const quantity = decimal(row.quantity.trim());
    const amount = row.amount.trim() ? decimal(row.amount.trim()) : null;
    if (!row.product.trim() || !row.presentation.trim() || !(quantity > 0) || Number.isNaN(amount)
      || (amount === null) !== Boolean(row.unknownReason.trim()) || !units.includes(row.unit) || !taxes.includes(row.taxStatus)) {
      throw new Error('Revisa el producto ' + (i + 1) + '. Indica un precio válido o el motivo por el que falta.');
    }
    return { ...row, product: row.product.trim(), presentation: row.presentation.trim(), quantity, amount,
      unknownReason: row.unknownReason.trim() || null, currency: 'USD', establishmentId };
  });
}

// One operator-managed feed. Never forward the user's session, location or search terms.
const readCatalog = catalogCircuit();

export async function findMenu(place, signal, endpoint = import.meta.env.VITE_MENU_CATALOG_URL) {
  if (!endpoint) return null;
  const url = new URL(endpoint);
  if (url.protocol !== 'https:' || url.username || url.password) throw new Error('Catálogo no autorizado.');
  const catalog = await readCatalog(() => download(url, signal), signal);
  const matches = catalog.filter(menu => menu?.establishmentId === place.id && menu?.name === place.name);
  if (matches.length > 1) throw new Error('Hay varios menús para el mismo local. Verifica la fuente antes de registrar.');
  return authorized(matches[0], place) ? matches[0] : null;
}

async function download(url, signal) {
  const response = await fetch(url, { signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
    credentials: 'omit', redirect: 'error', cache: 'no-store', referrerPolicy: 'no-referrer' });
  if (!response.ok || !response.headers.get('content-type')?.includes('application/json')) throw new Error('Catálogo no disponible.');
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let content = '', size = 0;
  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    size += value.length;
    if (size > 1024 * 1024) {
      await reader.cancel();
      throw new Error('El catálogo supera 1 MB.');
    }
    content += decoder.decode(value, { stream: true });
  }
  const catalog = JSON.parse(content + decoder.decode());
  if (!Array.isArray(catalog)) throw new Error('Catálogo no disponible.');
  return catalog;
}

export function authorized(menu, place) {
  const fields = ['reference', 'license', 'attribution', 'approvalReference', 'validUntil', 'observedOn', 'text'];
  return menu?.establishmentId === place.id && menu?.name === place.name &&
    fields.every(k => typeof menu[k] === 'string' && menu[k].trim()) &&
    ['storage', 'display', 'redistribution'].every(key => menu[key] === true) && menu.revoked === false &&
    /^\d{4}-\d\d-\d\d$/.test(menu.observedOn) && Number.isFinite(Date.parse(menu.observedOn)) &&
    new Date(menu.observedOn).toISOString().slice(0, 10) === menu.observedOn && menu.observedOn <= today() &&
    /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?Z$/.test(menu.validUntil) &&
    Date.parse(menu.validUntil) > Date.now() &&
    new Date(menu.validUntil).toISOString().slice(0, 10) === menu.validUntil.slice(0, 10);
}
