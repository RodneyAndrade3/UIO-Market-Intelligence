import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { displayPoint } from '../models/location.js';
import { categories, distanceText } from '../models/competition.js';
import { Icon } from './StudyMap.jsx';

export function CompetitionDialog({ client, study, scope, dialog, synthetic, saved, close }) {
  const element = useRef(null);
  const receipt = useRef({});
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [current, setCurrent] = useState(null);
  const title = dialog === 'add' ? 'Agregar local' : dialog.name;

  useEffect(() => {
    const node = element.current;
    node.showModal();
    const abort = new AbortController();
    if (dialog.id) {
      client.place(study.id, dialog, abort.signal).then(row => {
        if (!abort.signal.aborted) setCurrent(row);
      }).catch(() => { if (!abort.signal.aborted) setError('No se pudo consultar el local. Actualiza el estudio.'); });
    }
    return () => { abort.abort(); node.close(); };
  }, [dialog, client, study.id]);

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const input = Object.fromEntries(Array.from(new FormData(event.currentTarget), ([key, value]) => [key, value.trim()]));
    const accept = event.nativeEvent.submitter?.value === 'accept';
    const adding = dialog === 'add';
    if (!adding && !event.nativeEvent.submitter) return;
    const fingerprint = JSON.stringify([input, accept]);
    if (receipt.current.fingerprint !== fingerprint) receipt.current = { fingerprint, key: crypto.randomUUID() };
    setError('');
    setBusy(true);
    try {
      const key = receipt.current.key;
      const result = adding ? await client.addPlace(study.id, scope, {
        name: input.name, position: { latitude: Number(input.latitude), longitude: Number(input.longitude) },
        sourceReference: input.sourceReference,
      }, key) : await client.review(study.id, scope, current, accept, input.reason, key);
      saved(result);
    } catch (cause) {
      setError(cause instanceof TypeError ? 'Sin conexión. Vuelve a intentarlo.' : cause.message);
    } finally { setBusy(false); }
  }

  return <dialog className="study-dialog" ref={element} aria-labelledby="competition-title"
    onCancel={event => { event.preventDefault(); if (!busy) close(); }}>
    <div className="dialog-top"><h2 id="competition-title">{title}</h2>
      <button aria-label="Cerrar" disabled={busy} onClick={close}><Icon name="close" /></button></div>
    {synthetic && <p>Datos sintéticos · Solo para práctica</p>}
    {dialog === 'add' && <>
      <p>Registra una cafetería dentro del radio de {scope.maxRadiusM} m. Centro · {displayPoint(scope.center)}.</p>
      <form onSubmit={submit}>
        <label>Nombre del local<input name="name" required pattern=".*\S.*" maxLength="200" /></label>
        <label>Latitud<input type="number" required name="latitude" step="any" min="-90" max="90" /></label>
        <label>Longitud<input type="number" required name="longitude" step="any" min="-180" max="180" /></label>
        <label>Fuente de información<input name="sourceReference" placeholder="Ej. Visita al local"
          required pattern=".*\S.*" maxLength="500" /></label>
        <button className="gold" disabled={busy}>Guardar local</button>
      </form>
    </>}
    {dialog.id && !current && !error && <p role="status">Consultando local…</p>}
    {current && <>
      <p>{categories[current.category]} · {distanceText(dialog)}</p>
      {current.position && <p>{displayPoint(current.position)}</p>}
      <p>{current.attribution} · {current.sourceReference}</p>
      <p>{{ ACCEPTED: 'Validado', CORRECTED: 'Corregido', PENDING: 'Pendiente de revisión', REJECTED: 'Descartado' }[current.decision]}</p>
      {current.decision !== 'REJECTED' && <form onSubmit={submit}>
        <label>Motivo de la revisión<input name="reason" required pattern=".*\S.*" maxLength="500" /></label>
        <button className="gold" disabled={busy} value="accept">Validar</button>
        <button disabled={busy} value="discard">Descartar</button>
      </form>}
    </>}
    {busy && <p role="status">Guardando…</p>}
    {error && <p role="alert">{error}</p>}
  </dialog>;
}

CompetitionDialog.propTypes = {
  client: PropTypes.object.isRequired, study: PropTypes.object.isRequired, synthetic: PropTypes.bool,
  dialog: PropTypes.oneOfType([PropTypes.object, PropTypes.string]).isRequired,
  scope: PropTypes.object.isRequired, saved: PropTypes.func.isRequired, close: PropTypes.func.isRequired,
};
