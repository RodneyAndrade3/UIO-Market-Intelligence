import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { topics, kinds, verifiedReport, privatePdf, savePdf } from '../models/reports.js';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { Icon } from './StudyMap.jsx';
import './surveys.css';
import './reports.css';

function Evidence({ content }) {
  const { cut, ownerAccountId } = content.study;
  return <section className="survey-card">
    <h2>Información del estudio</h2>
    <p>Propietario · {ownerAccountId}</p>
    <p>Corte · <time dateTime={cut.cutoff}>{new Date(cut.cutoff).toLocaleString('es-EC')}</time></p>
    <p>Estudio v{cut.studyVersion} · Evidencias v{cut.evidenceVersion}</p>
    <h3>Cobertura y límites</h3>
    <p>{content.geographicCoverage}</p>
    <p className="survey-tip">{content.geographicCaution}</p>
    {content.limitations.map((line, i) => <p key={i}>{line}</p>)}
    <h3>Hallazgos y fuentes</h3>
    {content.sections.map(section => section.missing
      ? <p key={section.topic}>{topics[section.topic]} · Sin datos en este corte</p>
      : <article key={section.topic}>
        <h4>{topics[section.topic]}</h4>
        {section.findings.map(({ kind, source, sample, text }, i) => <div className="report-finding" key={i}>
          <strong>{kinds[kind]}</strong>
          <p>{text}</p>
          {sample && <p>Muestra · {sample.size} respuestas · {sample.limitations}</p>}
          <small>Fuente · {source.reference} · Versión {source.version} · {source.observedOn} · {source.rights}</small>
        </div>)}
      </article>)}
  </section>;
}
Evidence.propTypes = { content: PropTypes.object.isRequired };

function Notes({ initial, save, cancel, busy }) {
  const [rows, update] = useState(() => initial.map(note => ({ ...note, key: crypto.randomUUID() })));
  function submit(event) {
    event.preventDefault();
    const values = new FormData(event.currentTarget);
    save(rows.map(row => ({ topic: values.get('topic-' + row.key), text: values.get('note-' + row.key).trim() })));
  }
  return <form className="survey-card" onSubmit={submit}>
    <h2>Editar notas</h2>
    <p>Guardar crea una nueva versión en borrador y conserva los hallazgos originales.</p>
    {rows.map((row, i) => <fieldset key={row.key} disabled={busy}>
      <legend>Nota {i + 1}</legend>
      <label>Sección<select name={'topic-' + row.key} defaultValue={row.topic}>
        {Object.entries(topics).map(([key, label]) => <option key={key} value={key}>{label}</option>)}</select></label>
      <label>Texto de la nota<textarea required name={'note-' + row.key} maxLength={2048} defaultValue={row.text} /></label>
      <button type="button" onClick={() => update(rows.filter(r => r.key !== row.key))}>Quitar nota</button>
    </fieldset>)}
    <button type="button" className="navy" disabled={busy || rows.length >= 100}
      onClick={() => update([...rows, { topic: 'GAPS', key: crypto.randomUUID(), text: '' }])}>Añadir nota</button>
    <div className="survey-actions">
      <button type="button" disabled={busy} onClick={cancel}>Cancelar</button>
      <button className="gold" disabled={busy || (!rows.length && !initial.length)}>Guardar notas</button>
    </div>
  </form>;
}
Notes.propTypes = { initial: PropTypes.array.isRequired, save: PropTypes.func.isRequired,
  cancel: PropTypes.func.isRequired, busy: PropTypes.bool };

export default function Reports({ study, client, header, scope, back }) {
  const [report, show] = useState(null);
  const [busy, setBusy] = useState(false);
  const [error, notify] = useState('');
  const [notes, edit] = useState(false);
  const [confirmed, confirm] = useState(false);
  const [progress, update] = useState(null);
  const [unsaved, keep] = useState([]);
  const heading = useRef(null);
  const transfer = useRef(null);
  const api = client.reports(study.id, scope.revision);
  const content = report?.revision.content;
  const locked = busy || notes || !!unsaved.length;
  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
    return () => transfer.current?.abort();
  }, []);

  async function run(task, reportId, version, draft = []) {
    if (busy) return;
    setBusy(true);
    notify('');
    confirm(false);
    try {
      const next = verifiedReport(await task(), study.id, scope.revision.studyVersion, reportId, version);
      show(next);
    } catch (e) {
      show(null);
      keep(draft);
      notify(e?.constructor === Error ? e.message : 'No se pudo consultar la revisión. Vuelve a intentarlo.');
    } finally { edit(false); setBusy(false); }
  }
  async function download() {
    const controller = new AbortController();
    transfer.current = controller;
    setBusy(true);
    update(0);
    notify('');
    try {
      const blob = await privatePdf(api, report, controller.signal, update);
      controller.signal.throwIfAborted();
      if (!api.active()) throw new Error('La sesión ha cambiado.');
      update(null);
      if (!await savePdf(blob, report.current.version)) notify('Guardado cancelado.');
    } catch {
      show(null);
      notify(controller.signal.aborted ? 'Descarga cancelada.' : 'No se pudo descargar el PDF. Consulta la versión vigente.');
    } finally { transfer.current = null; setBusy(false); update(null); }
  }

  return <main className="dash new-study survey private-reports">
    <div className="dash-sky"><div inert={locked}>{header}</div><div className="dash-hero new-hero">
      <img src={skyline} alt="" /><button aria-label="Volver al estudio" disabled={locked} onClick={back}>
        <Icon name="arrow" /><span>Volver al estudio</span></button>
      <h1 tabIndex={-1} ref={heading}>Informe privado</h1>
    </div></div>
    <div className="survey-grid">
      <aside>
        <section className="survey-card">
          <h2>{study.businessIdea}</h2>
          <p>Piloto sintético · Quito · 500 m</p>
          <button className="navy" disabled={locked} onClick={() => run(api.last)}>Consultar último informe</button>
          <button className="gold" disabled={locked} onClick={() => run(api.create)}>Crear informe</button>
          {content && <form onSubmit={e => {
            e.preventDefault();
            const version = Number(new FormData(e.currentTarget).get('version'));
            run(() => api.read(report.reportId, version), report.reportId, version);
          }}>
            <label>Número de versión<input type="number" required name="version" min="1" disabled={locked} /></label>
            <button disabled={locked}>Consultar versión</button>
          </form>}
        </section>
        <div className="new-advice"><img src={guide + '#point'} alt="" />
          <div><h3>Mi recomendación</h3><p>Actualiza las brechas de información antes de crear el informe. Revisa las fuentes y las limitaciones de la muestra.</p></div>
        </div>
      </aside>
      <div className="survey-work">
        {error && <p role="alert">{error}</p>}
        {!!unsaved.length && <section className="survey-card">
          <p>Copia tus notas antes de volver a consultar el informe.</p>
          {unsaved.map((note, i) => <p key={i}>{topics[note.topic]} · {note.text}</p>)}
          <button onClick={() => keep([])}>Descartar texto</button>
        </section>}
        {busy && progress == null && <p role="status">Consultando la revisión…</p>}
        {!report && !error && !busy && <section className="survey-card">
          <h2>Revisión del estudio</h2>
          <p>Consulta el último informe o crea un borrador a partir del análisis vigente.</p>
          <p>Las notas del propietario se guardan por separado. Cada versión requiere aprobación antes de descargar el PDF.</p>
        </section>}
        {content && <>
          <section className="survey-card">
            <h2>{report.status === 'DRAFT' ? 'Borrador' : 'Revisado'} · Versión {report.current.version}</h2>
            <small>Informe · {report.reportId}</small>
            <small>Revisión · {report.current.revisionId}</small>
            <small>SHA-256 del contenido · {report.current.digest}</small>
          </section>
          <Evidence content={content} />
          {notes ? <Notes initial={content.humanEdits} busy={busy} cancel={() => { edit(false); notify(''); }}
            save={values => {
              if (values.some(note => !note.text)) return notify('Completa el texto de cada nota.');
              run(() => api.edit(report, values), report.reportId, report.current.version + 1, values);
            }} /> : <section className="survey-card">
            <h2>Notas del propietario</h2>
            {!content.humanEdits.length && <p>Aún no hay notas.</p>}
            {content.humanEdits.map(({ topic, text }, i) => <p key={i}><b>{topics[topic]}</b> · {text}</p>)}
            <button disabled={busy} onClick={() => { edit(true); confirm(false); }}>Editar notas</button>
            {report.status === 'DRAFT' ? <>
              <label className="survey-check"><input type="checkbox" checked={confirmed} disabled={busy}
                onChange={e => confirm(e.target.checked)} />Revisé esta versión, sus fuentes, notas y limitaciones.</label>
              <button className="gold" disabled={!confirmed || busy} onClick={() => run(async () => {
                const next = await api.review(report);
                if (next?.status !== 'REVIEWED' || next.current?.revisionId !== report.current.revisionId ||
                    next.current?.digest !== report.current.digest) throw new Error('La revisión cambió. Vuelve a consultarla.');
                return next;
              }, report.reportId, report.current.version)}>Aprobar revisión</button>
            </> : <>
              <p>Aprobada · {new Date(report.revision.review.reviewedAt).toLocaleString('es-EC')}</p>
              <p>El permiso de descarga dura hasta cinco minutos. Protege el archivo al guardarlo en tu dispositivo.</p>
              {progress == null ? <button className="gold" disabled={busy} onClick={download}>Descargar PDF privado</button>
                : <><progress aria-label="Descarga del PDF" max="100" value={progress} />
                  <button onClick={() => transfer.current?.abort()}>Cancelar descarga</button></>}
            </>}
          </section>}
        </>}
      </div>
    </div>
  </main>;
}
Reports.propTypes = { client: PropTypes.object.isRequired, study: PropTypes.object.isRequired, header: PropTypes.node,
  scope: PropTypes.object.isRequired, back: PropTypes.func.isRequired };
