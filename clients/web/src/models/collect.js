// MS-05 returns statistics for the whole result, repeated on every page.
export async function collect(fetchPage, studyId) {
  const first = await fetchPage(0);
  const { total } = first;
  const summary = row => [row.studyId, row.total, row.asOf, row.productId, row.currency, row.unit,
    row.n, row.min, row.median, row.mean, row.max];
  const invalid = () => new Error('Cambió la lista de precios.');
  if (first.studyId !== studyId || first.page !== 0 || !Number.isInteger(total) || total < 0 || total > 1000) throw invalid();
  const items = [...first.items];
  for (let page = 1; items.length < total; page++) {
    const next = await fetchPage(page);
    if (next.page !== page || !next.items.length || JSON.stringify(summary(next)) !== JSON.stringify(summary(first))) throw invalid();
    items.push(...next.items);
  }
  if (items.length !== total || items.some(row => !row.priceId || !row.revision) ||
      new Set(items.map(row => row.priceId)).size !== total) throw invalid();
  return { ...first, items };
}
