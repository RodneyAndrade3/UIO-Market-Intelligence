import { serialize } from './menu.js';

function checkRights(rights) {
  if (!rights || rights.revoked !== false || rights.storage !== true || rights.display !== true ||
      rights.redistribution !== true || !rights.approvalReference?.trim() ||
      (rights.validUntil != null && !(Date.parse(rights.validUntil) > Date.now()))) {
    throw new Error('Falta un permiso vigente para guardar, mostrar y compartir estos datos.');
  }
}

// Keep the same ids on retries. A lost HTTP reply must not create another observation.
export async function publish(call, path, revision, attempt) {
  const { source, rows, sourceId, targetId, commandId } = attempt;
  const send = (method, route, body) => call(path + '/evidence/' + route, { method, body, revision });
  const importBatch = source.details.method === 'CSV';
  const type = attempt.supplier ? 'SUPPLIER' : 'PRICE';
  const studyId = path.slice(1);
  checkRights(source.rights);
  const saved = await send('PUT', 'sources/' + sourceId, source);
  checkRights(saved.rights);
  let ids;
  if (importBatch) {
    const route = 'imports/' + targetId;
    const batch = await send('PUT', route + '?sourceId=' + sourceId + '&type=PRICE', serialize(rows));
    if (batch.state === 'INVALID') {
      const errors = batch.rows.flatMap((r, i) => r.error ? [i + 1] : []);
      throw new Error('Revisa duplicados o datos incorrectos en los productos ' + errors.join(', ') + '.');
    }
    if (!['PREPARED', 'CONFIRMED'].includes(batch.state)) throw new Error('No se pudo preparar el archivo.');
    const confirmed = await send('POST', route + '/confirm', { confirmed: true });
    if (confirmed.state !== 'CONFIRMED') throw new Error('No se pudo confirmar el archivo.');
    ids = confirmed.evidenceIds;
  } else {
    await send('PUT', 'items/' + targetId, { sourceId, value: attempt.supplier ? { supplier: attempt.supplier } : { price: rows[0] } });
    ids = [targetId];
  }
  if (!Array.isArray(ids) || ids.length !== rows.length || new Set(ids).size !== ids.length ||
      ids.some(id => !/^[a-f0-9-]{36}$/i.test(id))) {
    throw new Error('Los registros cambiaron. Revisa las evidencias.');
  }
  for (const id of ids) {
    const { current, currentRights } = await send('GET', 'items/' + id);
    checkRights(currentRights);
    if (current.id !== id || current.studyId !== studyId || current.sourceId !== sourceId ||
        (current.batchId ?? null) !== (importBatch ? targetId : null)) {
      throw new Error('La evidencia no corresponde a este registro.');
    }
    if (current.review === 'VERIFIED' && current.version === 2) continue;
    if (current.version !== 1 || current.review !== 'PENDING') throw new Error('La evidencia cambió. Actualiza el estudio.');
    await send('POST', 'items/' + id + '/review', {
      expectedVersion: 1, decision: 'VERIFY', reason: attempt.supplier
        ? 'Oferta y condiciones revisadas por el titular del estudio.'
        : 'Productos y precios revisados por el titular del estudio.',
    });
  }
  const route = 'publications/' + commandId;
  const command = await send('PUT', route, { targetId, importBatch });
  if (command.commandId !== commandId || command.targetId !== targetId || command.type !== type) {
    throw new Error('La publicación no corresponde a este registro.');
  }
  const result = command.state === 'PENDING' ? await send('POST', route + '/dispatch') : command;
  if (result.state === 'REJECTED') throw new Error('Publicación rechazada. Revisa los datos de la evidencia.');
  const receipt = result.receipt;
  if (result.state !== 'CONFIRMED' || receipt?.commandId !== commandId || receipt.studyId !== studyId ||
      receipt.type !== type || receipt.appliedCount !== ids.length || !receipt.receiptId || !receipt.appliedAt ||
      receipt.items?.length !== ids.length ||
      !ids.every(id => receipt.items.some(item => item.evidenceId === id && item.evidenceVersion === 2 && item.ownerRecordId))) {
    throw new Error('Publicación sin confirmar. Reintenta sin cambiar los datos para recuperar el recibo.');
  }
  return receipt;
}
