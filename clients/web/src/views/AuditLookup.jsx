import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { actions, kinds, outcomes } from '../models/audit.js';
import { Icon } from './StudyMap.jsx';
import './audit.css';

function AuditForm({ api, close, deny }) {
  const [fact, setFact] = useState(null);
  const [message, notify] = useState('');
  const [busy, setBusy] = useState(false);
  const abort = useRef(null);
  useEffect(() => () => abort.current?.abort(), []);

  async function lookup(event) {
    event.preventDefault();
    if (busy) return;
    setFact(null);
    notify('');
    setBusy(true);
    const controller = new AbortController();
    abort.current = controller;
    const id = new FormData(event.currentTarget).get('eventId');
    try {
      const result = await api.lookup(id, controller.signal);
      if (controller.signal.aborted) return;
      if (result.denied) return deny();
      if (result.invalid) notify('Introduce el UUID del evento en minúsculas.');
      else if (!result.fact) notify('Este evento no está disponible.');
      else setFact(result.fact);
    } catch {
      if (!controller.signal.aborted) notify('No se pudo consultar el evento. Inténtalo de nuevo.');
    } finally { if (!controller.signal.aborted) setBusy(false); }
  }

  return <section className="audit-lookup" aria-label="Consulta de auditoría">
    <h2>Consulta de auditoría</h2>
    <p>Consulta un evento autorizado del entorno local. Los identificadores son privados.</p>
    <form onSubmit={lookup} autoComplete="off">
      <label>Identificador del evento
        <input name="eventId" autoComplete="off" autoCapitalize="none" spellCheck={false} maxLength={36}
          required readOnly={busy} onChange={() => { setFact(null); notify(''); }} /></label>
      <button className="navy" disabled={busy}>{busy ? 'Consultando…' : 'Consultar evento'}</button>
      <button type="button" onClick={close}>Cerrar consulta</button>
    </form>
    {message && <p role="alert">{message}</p>}
    {fact && <dl>
      {[['Evento', fact.eventId], ['Acción', actions[fact.action]], ['Resultado', outcomes[fact.result]],
        ['Fecha UTC', fact.occurredAt], ['Actor', fact.actorId], ['Tipo de recurso', kinds[fact.resourceKind]],
        ['Recurso', fact.resourceId], ['Entorno', fact.environment], ['Correlación', fact.correlationId]]
        .map(([key, value]) => <div key={key}><dt>{key}</dt><dd>{value}</dd></div>)}
    </dl>}
  </section>;
}
AuditForm.propTypes = { api: PropTypes.object.isRequired, close: PropTypes.func.isRequired, deny: PropTypes.func.isRequired };

export function AuditLookup({ api }) {
  const [access, setAccess] = useState(null);
  const [open, setOpen] = useState(false);
  useEffect(() => {
    if (!api) return;
    let abort;
    function refresh() {
      abort?.abort();
      const check = new AbortController();
      abort = check;
      if (document.hidden) {
        setOpen(false);
        setAccess(null);
        return;
      }
      api.available(check.signal).then(allowed => {
        if (!check.signal.aborted) setAccess(allowed ? api : null);
      }).catch(() => { if (!check.signal.aborted) setAccess(null); });
    }
    refresh();
    const timer = setInterval(refresh, 60000);
    document.addEventListener('visibilitychange', refresh);
    return () => { clearInterval(timer); abort?.abort(); document.removeEventListener('visibilitychange', refresh); };
  }, [api]);
  if (!api || access !== api) return null;
  return open ? <AuditForm api={api} close={() => setOpen(false)} deny={() => { setAccess(null); setOpen(false); }} />
    : <button className="audit-open" onClick={() => setOpen(true)}><Icon name="chart" />Consultar auditoría</button>;
}
AuditLookup.propTypes = { api: PropTypes.object };
