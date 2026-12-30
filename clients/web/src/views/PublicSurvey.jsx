import { useEffect, useMemo, useState } from 'react';
import PropTypes from 'prop-types';
import logo from '../assets/uio-logo.png';
import { publicSurvey, submissionFor } from '../models/surveys.js';
import './dashboard.css';
import './surveys.css';

function Questionnaire({ form, api }) {
  const [busy, setBusy] = useState(false);
  const [receipt, setReceipt] = useState(null);
  const [error, setError] = useState('');
  const [attempt, setAttempt] = useState(null);

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    setError('');
    try {
      // Once transmitted, retry the same request even if the first response was lost.
      const payload = attempt ?? submissionFor(form, new FormData(event.currentTarget));
      setAttempt(payload);
      setBusy(true);
      const saved = await api.submit(payload);
      if (!saved?.id || !Number.isFinite(Date.parse(saved.recordedAt))) throw new Error('No se recibió el comprobante.');
      setReceipt(saved);
      setAttempt(null);
    } catch (e) {
      // Only a definitive rejection of the first attempt permits changing answers.
      if (!attempt && [400, 413].includes(e.status)) setAttempt(null);
      setError(e.constructor === Error ? e.message : 'Se perdió la conexión. Reintenta el mismo envío.');
    } finally { setBusy(false); }
  }

  if (receipt) return <section className="survey-card" role="status">
    <h2>Gracias por participar</h2><p>Tu respuesta quedó registrada.</p>
    <p>Comprobante <strong>{receipt.id}</strong></p>
    <time dateTime={receipt.recordedAt}>{new Date(receipt.recordedAt).toLocaleString('es-EC')}</time>
  </section>;

  return <form className="survey-card" onSubmit={submit} autoComplete="off">
    <h1>{form.title}</h1>
    <p className="survey-tip">Participar es voluntario. Usaremos tus respuestas para este estudio de mercado.
      La persona responsable verá resultados agregados. Evita incluir nombres, teléfonos u otros datos personales.
      Este formulario registra tus respuestas con un comprobante y la hora de envío. Puedes salir antes de enviarlas.</p>
    {form.prompts.map(({ prompt, mandatory, type, options }, i) => <fieldset key={i} disabled={busy || !!attempt}>
      <legend>{i + 1}. {prompt} {mandatory ? '(obligatoria)' : '(opcional)'}</legend>
      {type === 'TEXT' ? <textarea aria-label={prompt} name={'answer-' + (i + 1)} required={mandatory} maxLength={1000} />
        : options.map(option => <label className="survey-check" key={option}>
          <input type={type === 'SINGLE_CHOICE' ? 'radio' : 'checkbox'} name={'answer-' + (i + 1)}
            value={option} />{option}</label>)}
    </fieldset>)}
    <label className="survey-check"><input type="checkbox" required name="consent" disabled={busy || !!attempt} />
      He leído el aviso de participación y acepto el uso de mis respuestas en este estudio.</label>
    {error && <p role="alert">{error}</p>}
    <button className="gold" disabled={busy}>{busy ? 'Enviando…' : attempt ? 'Reintentar envío' : 'Enviar respuestas'}</button>
  </form>;
}
Questionnaire.propTypes = { form: PropTypes.object.isRequired, api: PropTypes.object.isRequired };

export default function PublicSurvey({ fragment }) {
  const api = useMemo(() => publicSurvey(fragment), [fragment]);
  const [state, setState] = useState({});
  const [version, retry] = useState(0);
  useEffect(() => {
    let active = true;
    api.form().then(form => { if (active) setState({ form }); })
      .catch(e => { if (active) setState({ error: e.constructor === Error ? e.message : 'No se pudo cargar la encuesta.' }); });
    return () => { active = false; };
  }, [api, version]);
  return <main className="dash survey">
    <div className="dash-sky"><header className="dash-bar"><span className="dash-logo">
      <img src={logo} alt="UIO Market Intelligence" /></span><b>Encuesta</b></header></div>
    <div className="survey-public">
      {state.form ? <Questionnaire api={api} form={state.form} /> : state.error
        ? <section className="survey-card"><p role="alert">{state.error}</p>
          <button className="navy" onClick={() => { setState({}); retry(x => x + 1); }}>Reintentar</button></section>
        : <p role="status">Abriendo encuesta…</p>}
    </div>
  </main>;
}
PublicSurvey.propTypes = { fragment: PropTypes.string.isRequired };
