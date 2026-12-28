import { useState } from 'react';
import PropTypes from 'prop-types';
import { surveyContent } from '../models/surveys.js';

export const types = { TEXT: 'Texto libre', SINGLE_CHOICE: 'Una opción', MULTIPLE_CHOICE: 'Varias opciones' };

export default function SurveyEditor({ revision, save, cancel, busy, template }) {
  const original = revision?.content ?? template;
  const plan = original?.recruitment;
  const [questions, setQuestions] = useState(() => original?.questions.map((q, key) => ({ ...q, key })) || []);
  const [error, setError] = useState('');
  function submit(event) {
    event.preventDefault();
    setError('');
    try {
      const content = surveyContent(new FormData(event.currentTarget), questions);
      save(content);
    } catch (err) { setError(err.message); }
  }

  return <form className="survey-card" onSubmit={submit} inert={busy} aria-busy={busy}>
    <h2>{revision ? 'Editar borrador' : 'Nueva encuesta'}</h2>
    <label>Título de la encuesta<input name="title" required maxLength={160} defaultValue={original?.title} /></label>
    <fieldset>
      <legend>Convocatoria</legend>
      <label>Público objetivo<input name="audience" defaultValue={plan?.audience} maxLength={500} /></label>
      <label>Método de convocatoria<input name="method" defaultValue={plan?.method} maxLength={500} /></label>
      <label>Meta de respuestas (opcional)<input name="responseTarget" type="number" min="1" max="500"
        defaultValue={plan?.responseTarget ?? ''} /></label>
      <label>Justificación de la muestra<textarea name="samplingRationale" maxLength={1000}
        defaultValue={plan?.samplingRationale ?? ''} /></label>
    </fieldset>
    {questions.map((q, i) => <fieldset key={q.key}>
      <legend>Pregunta {i + 1}</legend>
      <label>Pregunta<input name={'prompt-' + q.key} required maxLength={500} defaultValue={q.prompt} /></label>
      <label>Objetivo de la pregunta<input name={'purpose-' + q.key} required maxLength={500} defaultValue={q.purpose} /></label>
      <label>Justificación<textarea name={'rationale-' + q.key} required maxLength={1000} defaultValue={q.rationale} /></label>
      <label>Tipo de respuesta<select value={q.type} onChange={e => setQuestions(questions.map(row =>
        row.key === q.key ? { ...q, type: e.target.value } : row))}>
        {Object.entries(types).map(([value, title]) => <option key={value} value={value}>{title}</option>)}
      </select></label>
      {q.type !== 'TEXT' && <label>Opciones (una por línea)<textarea name={'options-' + q.key} required maxLength={2000}
        defaultValue={q.options?.join('\n')} /></label>}
      <label className="survey-check"><input type="checkbox" name={'mandatory-' + q.key} defaultChecked={q.mandatory} />
        Respuesta obligatoria</label>
      <button type="button" onClick={() => setQuestions(questions.filter(row => q.key !== row.key))}>Quitar pregunta</button>
    </fieldset>)}
    <button type="button" className="navy" disabled={questions.length >= 20}
      onClick={() => setQuestions([...questions, { key: crypto.randomUUID(), type: 'TEXT', mandatory: true }])}>
      Añadir pregunta</button>
    <p>{questions.length} de 20 preguntas. Puedes guardar un borrador incompleto.</p>
    {error && <p role="alert">{error}</p>}
    <div className="survey-actions">
      <button type="button" disabled={busy} onClick={cancel}>Cancelar</button>
      <button className="gold" disabled={busy}>Guardar borrador</button>
    </div>
  </form>;
}
SurveyEditor.propTypes = { template: PropTypes.object, revision: PropTypes.object, save: PropTypes.func.isRequired, cancel: PropTypes.func.isRequired,
  busy: PropTypes.bool.isRequired };
