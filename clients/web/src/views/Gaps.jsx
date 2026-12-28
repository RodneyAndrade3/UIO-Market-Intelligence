import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { topicLabels, stateLabels, verifiedGaps, gapDecision, relatedRows, eligibleRows } from '../models/gaps.js';
import { gapText } from '../models/gapText.js';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { Icon } from './StudyMap.jsx';
import Surveys from './Surveys.jsx';
import './surveys.css';
import './gaps.css';

function Review({ item, plan, busy, blocked, decide, editing, edit, openSurvey }) {
  const { gap, state, decisions } = item;
  const translate = value => gapText(value, plan.cut.context.area);
  const action = decisions.some(d => d.state === 'PROPOSED') ? item.action : translate(item.action);
  const related = relatedRows(plan, item);
  const eligible = eligibleRows(plan, item);
  const disabled = busy || blocked;
  return <section className="survey-card gap-detail">
    <span className="survey-badge">{stateLabels[state]} · Prioridad {gap.priority === 'HIGH' ? 'alta' : 'media'}</span>
    <h2>{topicLabels[gap.topic]}</h2>
    <p>{translate(gap.reason)}</p>
    <p><b>Consecuencia</b> · {translate(gap.consequence)}</p>
    <p><b>Fuente sugerida</b> · {translate(gap.suggestedSource)}</p>
    {!!gap.audienceHypotheses.length && <div>
      <h3>Hipótesis de público</h3>
      <p>Confirma estos grupos antes de convocarlos. La demanda sigue sin comprobarse.</p>
      <ul>{gap.audienceHypotheses.map(value => <li key={value}>{translate(value)}</li>)}</ul>
    </div>}
    {!!related.length && <details>
      <summary>Evidencias relacionadas ({related.length})</summary>
      {related.map(({ evidence, source, observedOn, sourceRights, conflicting, limitation, price }) =>
        <article key={evidence.id}>
          <b>Evidencia {evidence.id} · v{evidence.version}</b>
          <p>Fuente {source.id} · v{source.version} · {observedOn}</p>
          <p>{sourceRights}</p>
          {price && <p>{price.amount == null ? 'Precio desconocido · ' + price.unknownReason : 'Precio observado · ' + price.amount}</p>}
          {conflicting && <p>Datos en conflicto</p>}
          {limitation && <p>Limitación · {limitation}</p>}
        </article>)}
    </details>}
    <div className="gap-action"><h3>Acción de seguimiento</h3><p>{action}</p></div>
    {!!decisions.length && <details>
      <summary>Historial de decisiones ({decisions.length})</summary>
      {decisions.map((d, i) => <article key={i}>
        <b>{d.state === 'PROPOSED' ? 'Acción editada' : stateLabels[d.state]}</b> · <time>{new Date(d.at).toLocaleString('es-EC')}</time>
        {d.action && <p>{d.action}</p>}{d.outcome && <p>{d.outcome}</p>}
        {d.evidence && <p>Evidencia {d.evidence.id} · v{d.evidence.version}</p>}
      </article>)}
    </details>}
    {state === 'COMPLETED' && <p>Acción completada. Vuelve a evaluar las evidencias para verificar si se resolvió la brecha.</p>}
    {editing === 'DISMISS' ? <div>
      <p>La acción quedará descartada en esta versión. ¿Quieres continuar?</p>
      <div className="survey-actions">
        <button className="navy" disabled={disabled} onClick={() => decide('DISMISS')}>Confirmar descarte</button>
        <button disabled={busy} onClick={() => edit('')}>Cancelar</button>
      </div>
    </div> : editing ? <form onSubmit={e => {
      e.preventDefault();
      const data = new FormData(e.currentTarget);
      decide(editing, data.get('note'), data.get('evidence'));
    }}>
      <label>{editing === 'EDIT' ? 'Editar acción' : 'Resultado obtenido'}
        <textarea name="note" maxLength={2000} disabled={busy} rows={4}
          defaultValue={editing === 'EDIT' ? action : ''} required={editing === 'EDIT' || !eligible.length} /></label>
      {editing === 'COMPLETE' && !!eligible.length && <label>Evidencia del estudio
        <select name="evidence" disabled={busy}><option value="">Solo registrar el resultado</option>
          {eligible.map(row => <option value={row.evidence.id} key={row.evidence.id}>
            {row.observedOn} · {row.evidence.id} · v{row.evidence.version}</option>)}
        </select></label>}
      <div className="survey-actions">
        <button className="navy" disabled={disabled}>{editing === 'EDIT' ? 'Guardar acción' : 'Confirmar resultado'}</button>
        <button type="button" disabled={busy} onClick={() => edit('')}>Cancelar</button>
      </div>
    </form> : !plan.superseded && <div className="survey-actions">
      {state === 'PROPOSED' && <>
        <button className="gold" disabled={disabled} onClick={() => decide('ACCEPT')}>Aceptar acción</button>
        <button disabled={disabled} onClick={() => edit('EDIT')}>Editar acción</button>
        <button disabled={disabled} onClick={() => edit('DISMISS')}>Descartar acción</button>
      </>}
      {state === 'ACCEPTED' && <button className="gold" disabled={disabled} onClick={() => decide('START')}>Iniciar acción</button>}
      {state === 'IN_PROGRESS' && <button className="gold" disabled={disabled} onClick={() => edit('COMPLETE')}>Completar acción</button>}
      {openSurvey && <button className="navy" disabled={disabled} onClick={openSurvey}>Revisar propuesta de encuesta</button>}
    </div>}
  </section>;
}
Review.propTypes = { item: PropTypes.object.isRequired, plan: PropTypes.object.isRequired, busy: PropTypes.bool,
  blocked: PropTypes.bool, decide: PropTypes.func, editing: PropTypes.string, edit: PropTypes.func, openSurvey: PropTypes.func };

export default function Gaps({ client, study, scope, header, back }) {
  const [result, setResult] = useState(null);
  const [topic, choose] = useState('');
  const [editing, edit] = useState('');
  const [busy, setBusy] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [error, setError] = useState('');
  const [unsaved, keep] = useState('');
  const [survey, setSurvey] = useState(false);
  const heading = useRef(null);
  const { plan, suggestedSurvey } = result ?? {};
  const item = plan?.recommendations.find(r => r.gap.topic === topic) ?? plan?.recommendations[0];
  const api = client.gaps(study.id, scope.revision);
  const locked = busy || !!editing || !!unsaved;
  useEffect(() => {
    if (!survey) {
      heading.current.focus({ preventScroll: true });
      heading.current.closest('main').scrollIntoView?.();
    }
  }, [survey]);

  async function update(operation, expected, draft = '') {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      const value = verifiedGaps(await operation(), study.id, scope.revision.studyVersion, expected);
      setResult(value);
      setBlocked(false);
      edit('');
    } catch (e) {
      setError(e instanceof Error && e.constructor === Error ? e.message : 'No se pudo confirmar la operación. Actualiza el análisis.');
      setBlocked(true);
      setResult(null);
      edit('');
      keep(draft);
    } finally { setBusy(false); }
  }

  function decide(action, note, link) {
    try {
      const command = gapDecision(plan, item, action, note, link);
      update(() => api.decide(command), plan.cut.key, command.text);
    } catch (e) { setError(e.message); }
  }

  if (survey) return <Surveys {...{ client, study, scope, header }} suggestion={suggestedSurvey} back={() => setSurvey(false)} />;

  return <main className="dash new-study survey gaps">
    <div className="dash-sky"><div inert={locked}>{header}</div><div className="dash-hero new-hero">
      <img src={skyline} alt="" /><button aria-label="Volver al estudio" disabled={locked} onClick={back}><Icon name="arrow" /><span>Volver al estudio</span></button>
      <h1 tabIndex={-1} ref={heading}>Brechas de información</h1>
    </div></div>
    <div className="survey-grid">
      <aside>
        <section className="survey-card">
          <h2>{study.businessIdea}</h2>
          <p>Piloto sintético · Quito · 500 m</p>
          {plan && <small>Estudio v{plan.cut.key.studyVersion} · Evidencias v{plan.cut.key.evidenceVersion} · Plan v{plan.revision}</small>}
          <button className="gold" disabled={locked} onClick={() => update(api.assess)}>
            {plan || blocked ? 'Actualizar análisis' : 'Evaluar evidencias'}</button>
          {plan && <button disabled={locked || blocked} onClick={() => update(() => api.read(plan.cut.key), plan.cut.key)}>
            Consultar esta versión</button>}
          {plan?.recommendations.map(r => <button className="survey-row" key={r.gap.topic}
            aria-pressed={r === item} disabled={locked || blocked} onClick={() => { choose(r.gap.topic); setError(''); }}>
            {topicLabels[r.gap.topic]}<small>{stateLabels[r.state]}</small></button>)}
        </section>
        <div className="new-advice"><img src={guide + '#point'} alt="" />
          <div><h3>Mi recomendación</h3>
            <p>Revisa la fuente y las limitaciones de cada dato antes de decidir el siguiente paso.</p></div>
        </div>
      </aside>
      <div className="survey-work">
        {busy && <p role="status">Consultando el análisis…</p>}
        {error && <p role="alert">{error}</p>}
        {unsaved && <section className="survey-card">
          <label>Copia tu texto antes de actualizar<textarea readOnly value={unsaved} /></label>
          <button className="navy" onClick={() => keep('')}>Descartar texto</button>
        </section>}
        {!plan && !busy && !error && <section className="survey-card">
          <h2>¿Qué falta por comprobar?</h2>
          <p>{study.objective}</p>
          <p>Evalúa la información autorizada de clientes, competencia, productos, precios y proveedores para definir las próximas acciones.</p>
        </section>}
        {plan?.superseded && <p role="status">Esta versión fue sustituida. Actualiza el análisis para decidir.</p>}
        {plan && !item && <p className="survey-card">El análisis no señala brechas en esta versión. La cobertura sigue siendo sintética.</p>}
        {item && <Review {...{ item, plan, busy, blocked, decide, editing, edit }}
          openSurvey={item.gap.topic === 'CUSTOMERS' && suggestedSurvey ? () => setSurvey(true) : undefined} />}
      </div>
    </div>
  </main>;
}
Gaps.propTypes = { client: PropTypes.object.isRequired, study: PropTypes.object.isRequired, header: PropTypes.node,
  scope: PropTypes.object.isRequired, back: PropTypes.func.isRequired };
