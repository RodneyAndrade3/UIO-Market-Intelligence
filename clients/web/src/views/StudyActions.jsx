import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { Icon, StudyMap } from './StudyMap.jsx';

const headings = { new: 'Nuevo estudio', all: 'Mis estudios', pin: 'Mapa de competencia',
  chart: 'Informe del estudio', continue: 'Continuar estudio' };

export function StudyActions({ client, study, modal, info, close, refresh, page, choose, loadMore }) {
  const dialog = useRef(null);
  const receipt = useRef({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [index, setIndex] = useState(0);
  const task = info.tasks.find(row => row.icon === modal);
  const item = task?.items[index];
  const scope = info.scope;
  useEffect(() => {
    const element = dialog.current;
    element.showModal();
    return () => element.close();
  }, []);

  async function save(payload, operation) {
    if (busy) return;
    setBusy(true);
    setError('');
    const fingerprint = JSON.stringify(payload);
    if (receipt.current.fingerprint !== fingerprint) receipt.current = { fingerprint, key: crypto.randomUUID() };
    try {
      const result = await operation(receipt.current.key);
      if (['FAILED', 'PARTIAL', 'EMPTY'].includes(result.outcome)) {
        setError({ EMPTY: 'La búsqueda no encontró locales.', PARTIAL: 'Resultados parciales. Actualiza para verlos.',
          FAILED: 'La fuente no respondió. Actualiza antes de hacer otra búsqueda.' }[result.outcome]);
      } else refresh(modal === 'new' ? result : null);
    } catch (cause) {
      setError(cause instanceof TypeError ? 'No hay conexión. Vuelve a intentarlo.' : cause.message);
    } finally { setBusy(false); }
  }

  function create(event) {
    event.preventDefault();
    const input = Object.fromEntries(Array.from(new FormData(event.currentTarget), ([k, v]) => [k, v.trim()]));
    if (!input.objective || !input.businessIdea) return setError('Escribe la idea y el objetivo.');
    save(input, key => client.create(input, key));
  }

  return <dialog className="study-dialog" ref={dialog} aria-labelledby="dialog-title"
    onCancel={event => { event.preventDefault(); if (!busy) close(); }}>
    <div className="dialog-top"><h2 id="dialog-title">{task?.label || headings[modal]}</h2>
      <button aria-label="Cerrar" disabled={busy} onClick={close}><Icon name="close" /></button></div>
    {modal === 'new' && <form onSubmit={create}>
      <label>Idea de negocio<input name="businessIdea" required maxLength="500" placeholder="Ej. Cafetería de especialidad" /></label>
      <label>Objetivo<textarea name="objective" required maxLength="2000" rows="3" /></label>
      <label>Público propuesto (opcional)<input name="proposedAudience" maxLength="1000" /></label>
      <p>Zona piloto de Quito · 500 m · Datos sintéticos de cafeterías.</p>
      <button disabled={busy} className="gold">Crear estudio</button>
    </form>}
    {modal === 'all' && <div className="study-picker">
      {page.rows.map(row => <button key={row.id} onClick={() => choose(row)}>{row.businessIdea}
        <small>{new Date(row.createdAt).toLocaleString('es-EC')}</small></button>)}
      {page.error ? <button onClick={() => refresh()}>Reintentar</button>
        : page.more && <button disabled={page.loading} onClick={loadMore}>Cargar más</button>}
    </div>}
    {['continue', 'pin', 'chart'].includes(modal) && <>
      <h3>{study.businessIdea}</h3><p>{study.objective}</p>
      <p>{study.synthetic && 'Datos sintéticos · '}Quito {scope && '· ' + scope.maxRadiusM + ' m'}</p>
      {modal === 'pin' && <>
        <StudyMap info={info} />
        {scope && <p>Centro WGS84 · {scope.center.latitude}, {scope.center.longitude}. Norte arriba. Solo se ubican locales con coordenadas.</p>}
        <ol>{info.places?.map(p => <li key={p.id}>{p.name} · {p.position
          ? [p.position.latitude, p.position.longitude].join(', ') : 'Sin coordenadas'}<br />{p.attribution}</li>)}</ol>
      </>}
      {modal === 'chart' && <>
        {info.metrics.map(([count, label]) => <div className="report" key={label}>
          <strong>{label}</strong> {count ?? 'Sin datos'}</div>)}
        <p>Los totales incluyen registros por revisar. Precios y proveedores corresponden a evidencias visibles.</p>
        {info.truncated && <p>Vista parcial de hasta 100 registros por fuente.</p>}
        <ul>{info.tasks.map(row => <li key={row.icon}>{row.label}</li>)}</ul>
      </>}
      {modal === 'continue' && <>
        {study.proposedAudience && <p>Público propuesto · {study.proposedAudience}</p>}
        {scope && <><p>Cada búsqueda de cafeterías consume una consulta del cupo diario.</p>
          <button className="gold" disabled={busy}
            onClick={() => save(scope, key => client.discover(study.id, scope, key))}>Buscar competidores</button></>}
        <p>Revisa los pendientes de este estudio con la guía del panel.</p>
      </>}
      {info.partial && <p>Faltan datos por consultar.</p>}
      <button disabled={busy} onClick={() => refresh()}>Actualizar panel</button>
    </>}
    {item && <>
      <p>{study.businessIdea} · {index + 1} de {task.items.length}</p>
      <Review key={item.id} {...{ client, item, study, busy, scope }} submit={(accept, reason) =>
        save([item.id, accept, reason], key => client.review(study.id, scope, item, accept, reason, key))} />
      {task.items.length > 1 && <button disabled={busy} onClick={() => {
        setIndex((index + 1) % task.items.length); setError('');
      }}>Siguiente pendiente <Icon name="arrow" /></button>}
    </>}
    {busy && <p role="status">Guardando…</p>}
    {error && <p role="alert">{error}</p>}
    {error && item && <button onClick={() => refresh()}>Actualizar panel</button>}
  </dialog>;
}
StudyActions.propTypes = {
  client: PropTypes.object.isRequired, study: PropTypes.object, modal: PropTypes.string.isRequired,
  info: PropTypes.object.isRequired, page: PropTypes.object.isRequired, close: PropTypes.func.isRequired,
  refresh: PropTypes.func.isRequired, choose: PropTypes.func.isRequired, loadMore: PropTypes.func.isRequired,
};

function Review({ client, item, study, scope, busy, submit }) {
  const [record, setRecord] = useState(null);
  useEffect(() => {
    if (item.decision) return;
    const abort = new AbortController();
    client.evidence(study.id, item, abort.signal).then(value => {
      if (!abort.signal.aborted) setRecord(value);
    }).catch(() => { if (!abort.signal.aborted) setRecord(false); });
    return () => abort.abort();
  }, [client, item, study.id]);
  if (!item.decision && record === null) return <p role="status">Consultando evidencia…</p>;
  if (!item.decision && (!record || record.current.version !== item.version)) return <p role="alert">El registro cambió o no está disponible. Actualiza el panel.</p>;
  const entry = record?.current.value.price ?? record?.current.value.supplier;
  return <>
    {item.decision ? <><h3>{item.name}</h3><p>{item.attribution} · {item.sourceReference}</p>
      {item.position && <p>{item.position.latitude}, {item.position.longitude}</p>}</>
      : <><h3>{entry.product || entry.name}</h3>
        <p>{entry.presentation || entry.input} · {entry.amount == null ? 'Importe desconocido' : entry.currency + ' ' + entry.amount}</p>
        {entry.unknownReason && <p>{entry.unknownReason}</p>}
        {entry.validThrough && <p>Vigencia · {entry.validThrough}</p>}
        {entry.conditions && <p>{entry.conditions}</p>}
        <p>{record.provenance.details.attribution} · {record.current.observedOn}</p>
        {record.stale && <p>Esta evidencia está desactualizada.</p>}</>}
    {scope ? <form onSubmit={event => {
      event.preventDefault();
      const reason = event.currentTarget.elements.reason.value.trim();
      if (reason && event.nativeEvent.submitter) submit(event.nativeEvent.submitter.value === 'accept', reason);
    }}>
      <label>Motivo de la revisión<input name="reason" required pattern=".*\S.*" maxLength="500" /></label>
      <button className="gold" disabled={busy} value="accept">Validar</button>
      <button disabled={busy} value="discard">Descartar</button>
    </form> : <p>Actualiza la zona para poder guardar la revisión.</p>}
  </>;
}
Review.propTypes = { client: PropTypes.object.isRequired, item: PropTypes.object.isRequired, study: PropTypes.object.isRequired,
  scope: PropTypes.object, busy: PropTypes.bool.isRequired, submit: PropTypes.func.isRequired };
