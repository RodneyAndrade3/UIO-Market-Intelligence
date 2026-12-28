import { useEffect, useMemo, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { shareOrigin, publicLink } from '../models/surveys.js';
import { Icon } from './StudyMap.jsx';
import SurveyEditor, { types } from './SurveyEditor.jsx';
import './surveys.css';

const states = { DRAFT: 'Borrador', APPROVED: 'Aprobada', PUBLISHED: 'Publicada', EXPIRED: 'Vencida',
  CLOSED: 'Cerrada', REVOKED: 'Revocada' };

function Results({ summary, questions }) {
  return <section className="survey-card" aria-label="Resultados agregados">
    <h2>Resultados</h2>
    <p>Recibidas {summary.received} · Excluidas {summary.excluded}</p>
    {summary.questions.map(({ position, denominator, missing, options }) =>
      <div key={position} className="survey-result">
        <h3>{position}. {questions[position - 1].prompt}</h3>
        <p>{denominator} {denominator === 1 ? 'respuesta' : 'respuestas'} · {missing} sin responder</p>
        {options.map(({ option, votes, percent }) => <div key={option}>
          <b>{option}</b> · {votes} {percent == null ? '· Sin datos' : '· ' + percent + '%'}
          {percent != null && <progress aria-label={option} max="100" value={percent} />}
        </div>)}
      </div>)}
    <small>Los porcentajes usan las respuestas de cada pregunta. Con varias opciones pueden sumar más del 100 %.</small>
  </section>;
}
Results.propTypes = { summary: PropTypes.object.isRequired, questions: PropTypes.array.isRequired };

function Review({ item, edit, api, run, busy, link, summary }) {
  const [confirmed, confirm] = useState(false);
  const [action, setAction] = useState('');
  const origin = shareOrigin();
  const { id, content, status } = item;
  const { questions, recruitment } = content;
  const [error, setError] = useState('');
  const [copied, setCopied] = useState(false);

  function publish(event) {
    event.preventDefault();
    const closes = new Date(new FormData(event.currentTarget).get('end'));
    if (!(closes.getTime() > Date.now())) return setError('Indica una fecha de cierre futura.');
    setError('');
    run(async () => ({ link: publicLink(origin, (await api.publish(item, closes.toISOString())).token),
      item: { ...item, status: 'PUBLISHED' } }));
  }

  return <>
    <section className="survey-card">
      <span className="survey-badge">{states[status]} · Versión {item.version}</span>
      <h2>{content.title}</h2>
      {recruitment && <div>
        <h3>{recruitment.audience}</h3><p>{recruitment.method}</p>
        {recruitment.responseTarget && <p>Meta de {recruitment.responseTarget} respuestas</p>}
        <p>{recruitment.samplingRationale}</p>
      </div>}
      {questions.map((q, i) => <div key={i} className="survey-result">
        <h3>{i + 1}. {q.prompt}</h3><p>{types[q.type]} · {q.mandatory ? 'Obligatoria' : 'Opcional'}</p>
        {!!q.options.length && <p>{q.options.join(' · ')}</p>}
        <p><b>Objetivo</b> · {q.purpose}</p><p><b>Justificación</b> · {q.rationale}</p>
      </div>)}
      {status === 'DRAFT' && <>
        {questions.length && recruitment ? <label className="survey-check">
          <input type="checkbox" checked={confirmed} onChange={e => confirm(e.target.checked)} />
          Confirmo el público y la convocatoria. Revisé esta versión y entiendo que no podré editarla después de aprobarla.
        </label> : <p>Antes de aprobar, añade al menos una pregunta y completa la convocatoria.</p>}
        <div className="survey-actions">
          <button onClick={edit} disabled={busy}>Editar</button>
          <button className="gold" disabled={busy || !confirmed}
            onClick={() => run(async () => ({ item: await api.approve(item) }))}>Aprobar versión</button>
        </div>
      </>}
      {status === 'APPROVED' && (origin ? <form onSubmit={publish}>
        <label>Cierre (hora local)<input type="datetime-local" required name="end" /></label>
        <p>El enlace se activará al publicar. Solo podrás copiarlo en esta pantalla.</p>
        <button className="gold" disabled={busy}>Publicar encuesta</button>
      </form> : <p>Configura la dirección web pública del proyecto o publica desde la web.</p>)}
      {link && <>
        <label>Enlace para compartir<input autoComplete="off" spellCheck={false} readOnly value={link} onFocus={e => e.target.select()} /></label>
        <button className="gold" onClick={async () => {
          try { await navigator.clipboard.writeText(link); setCopied(true); setError(''); }
          catch { setError('Selecciona el enlace y cópialo manualmente.'); }
        }}>{copied ? 'Enlace copiado' : 'Copiar enlace'}</button>
        <p>Guarda el enlace antes de salir. Cualquier persona con el enlace puede responder.</p>
      </>}
      {status === 'PUBLISHED' && (action ? <div>
        <p>Se bloquearán nuevas respuestas y se conservarán los resultados. Esta acción es definitiva.</p>
        <div className="survey-actions">
          <button disabled={busy} onClick={() => setAction('')}>Cancelar</button>
          <button className="navy" disabled={busy} onClick={() => run(async () => {
            await api[action](id);
            return { item: { ...item, status: action === 'close' ? 'CLOSED' : 'REVOKED' }, link: '' };
          })}>{action === 'close' ? 'Confirmar cierre' : 'Confirmar revocación'}</button>
        </div>
      </div> : <div className="survey-actions">
        <button disabled={busy} onClick={() => setAction('close')}>Cerrar encuesta</button>
        <button disabled={busy} onClick={() => setAction('revoke')}>Revocar enlace</button>
      </div>)}
      {!['DRAFT', 'APPROVED'].includes(status) &&
        <button className="navy" disabled={busy} onClick={() => run(async () => ({ summary: await api.summary(id) }))}>
          {summary ? 'Actualizar resultados' : 'Resultados'}</button>}
      {error && <p role="alert">{error}</p>}
    </section>
    {summary && <Results {...{ summary, questions }} />}
  </>;
}
Review.propTypes = { item: PropTypes.object.isRequired, edit: PropTypes.func.isRequired, api: PropTypes.object.isRequired,
  run: PropTypes.func.isRequired, busy: PropTypes.bool.isRequired, link: PropTypes.string, summary: PropTypes.object };

export default function Surveys({ client, study, header, scope, back, suggestion }) {
  const api = useMemo(() => client.surveys(study.id, scope.revision), [client, study.id, scope.revision]);
  const [items, setItems] = useState(null);
  const [load, refresh] = useState(0);
  const [current, select] = useState({});
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const { item, editing, template } = current;
  const heading = useRef(null);
  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
  }, []);
  useEffect(() => {
    const abort = new AbortController();
    api.list(abort.signal).then(data => {
      if (!Array.isArray(data?.items) || data.items.some(row => row.studyId !== study.id ||
          !row.content?.title || !states[row.status] || !Array.isArray(row.content.questions))) {
        throw new Error('No se pudo verificar la lista de encuestas.');
      }
      if (!abort.signal.aborted) setItems(data.items);
    }).catch(e => {
      if (!abort.signal.aborted) setError(e.constructor === Error ? e.message :
        'No se pudieron cargar las encuestas. Vuelve a intentarlo en unos minutos.');
    });
    return () => abort.abort();
  }, [api, load, study.id]);
  function show(value) {
    setError('');
    select(value);
  }
  async function run(action) {
    if (busy) return;
    setError('');
    setBusy(true);
    try {
      const result = await action();
      if (result.summary && (result.summary.version !== item.version || !Array.isArray(result.summary.questions) ||
        result.summary.questions.some(q => !item.content.questions[q.position - 1] || !Array.isArray(q.options)))) {
        throw new Error('Los resultados no corresponden a esta versión. Actualiza las encuestas.');
      }
      if (result.item) setItems(prev => [result.item, ...prev.filter(row => row.id !== result.item.id)]);
      show({ ...current, ...result, editing: false });
    } catch (e) {
      setError(e.constructor === Error ? e.message : 'Operación sin confirmar. Actualiza las encuestas antes de continuar.');
    } finally { setBusy(false); }
  }
  return <main className="dash new-study survey">
    <div className="dash-sky"><div inert={busy || editing}>{header}</div><div className="dash-hero new-hero">
      <img src={skyline} alt="" /><button aria-label={suggestion ? 'Volver al análisis' : 'Volver al estudio'} disabled={busy || editing} onClick={back}><Icon name="arrow" />
        <span>{suggestion ? 'Volver al análisis' : 'Volver al estudio'}</span></button>
      <h1 tabIndex={-1} ref={heading}>Encuestas</h1>
    </div></div>
    <div className="survey-grid">
      <aside>
        <div className="survey-card">
          <h2>{study.businessIdea}</h2>
          {suggestion && <>
            <p>La propuesta de análisis es editable. Confirma el público y las preguntas antes de aprobarla.</p>
            <button className="navy" disabled={!items || busy || editing || items.length >= 5}
              onClick={() => show({ editing: true, template: suggestion })}>Usar propuesta de análisis</button>
          </>}
          <button className="gold" disabled={!items || busy || editing || items.length >= 5}
            onClick={() => show({ editing: true })}>Nueva encuesta</button>
          {items?.map(row => <button className="survey-row" aria-pressed={item?.id === row.id} key={row.id}
            onClick={() => show({ item: row })} disabled={busy || editing || item?.id === row.id}>
            {row.content.title}<small>{states[row.status]}</small></button>)}
          <button disabled={busy || editing} onClick={() => { show({}); setItems(null); refresh(n => n + 1); }}>Actualizar encuestas</button>
        </div>
        <div className="new-advice"><img src={guide + '#point'} alt="" />
          <div><h3>Mi recomendación</h3>
            <p>Pregunta por una decisión concreta. Explica qué te falta saber y evita pedir datos personales.</p></div>
        </div>
      </aside>
      <div className="survey-work">
        {editing ? <SurveyEditor template={template} revision={item} cancel={() => show({ item })} busy={busy}
          save={content => run(async () => ({ item: item ? await api.edit(item, content) : await api.create(content) }))} />
          : item ? <Review key={item.id + '-' + item.version} {...{ ...current, api, busy, run }}
            edit={() => show({ item, editing: true })} />
            : items ? <section className="survey-card"><h2>{items.length ? 'Selecciona una encuesta' : 'Crea tu primera encuesta'}</h2>
              <p>Puedes preparar hasta cinco encuestas por estudio y añadir hasta veinte preguntas en cada una.</p></section>
              : !error && <p role="status">Consultando encuestas…</p>}
        {error && <p role="alert">{error}</p>}
      </div>
    </div>
  </main>;
}
Surveys.propTypes = { client: PropTypes.object.isRequired, study: PropTypes.object.isRequired,
  suggestion: PropTypes.object, header: PropTypes.node, scope: PropTypes.object.isRequired, back: PropTypes.func.isRequired };
