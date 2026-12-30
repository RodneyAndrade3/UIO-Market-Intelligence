import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { Icon } from './StudyMap.jsx';
import './new-study.css';

const advice = {
  businessIdea: ['Tu idea de negocio', 'Cuenta qué ofreces y qué distingue a tu cafetería.', 'wave'],
  objective: ['Un buen objetivo', 'Indica qué vas a comparar y en qué zona.', 'point'],
  proposedAudience: ['¿Para quién es?', 'Piensa en quién te compraría y a qué hora.', 'present'],
  zone: ['Una zona fija', 'Compara solo las cafeterías del radio de prueba.', 'up'],
};

function StudyZone({ explain }) {
  return <section className="new-zone" aria-labelledby="zone-title">
    <h2 id="zone-title"><Icon name="pin" />Zona del estudio</h2>
    <div className="zone-preview" aria-hidden="true">
      <svg viewBox="-300 -110 600 220" preserveAspectRatio="xMidYMid slice">
        <defs>
          <pattern id="blocks" width="96" height="80" patternUnits="userSpaceOnUse" patternTransform="rotate(21)">
            <path fill="#deebff" d="M0 0h96v80H0z"/>
            <path fill="none" stroke="white" strokeWidth="2" d="M0 0H96V80H0ZM0 31h96M24 0v31m40 0v49M48 0v80M0 55h48m25-55v31"/>
          </pattern>
        </defs>
        <rect x="-300" y="-110" width="600" height="220" fill="url(#blocks)" />
        <path fill="none" stroke="white" strokeWidth="7"
          d="M-254 130l97-252M-95 125l94-245M62 130l95-250M-310-46l116 44 108 51L110 83Q209 99 310 63M-85-130L33-53 310 39M208 112L171 34Q148-4 225-122"/>
      </svg>
      <span className="zone-radius"><span><Icon name="coffee" /></span></span>
    </div>
    <strong>Quito · Radio de 500 m</strong>
    <button type="button" onClick={() => {
      explain();
      document.getElementById('study-tip').scrollIntoView?.({ block: 'nearest' });
    }} onFocus={explain} aria-controls="study-tip">
      <Icon name="info" />Datos sintéticos de cafeterías
    </button>
  </section>;
}
StudyZone.propTypes = { explain: PropTypes.func.isRequired };

export function NewStudy({ client, header, cancel, created }) {
  const [topic, setTopic] = useState('businessIdea');
  const [title, tip, pose] = advice[topic];
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [invalid, setInvalid] = useState('');
  const receipt = useRef({});
  const heading = useRef(null);
  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
  }, []);

  async function submit(event) {
    event.preventDefault();
    if (busy) return;
    const form = event.currentTarget;
    const input = Object.fromEntries(Array.from(new FormData(form), ([key, value]) => [key, value.trim()]));
    const missing = ['businessIdea', 'objective'].find(key => !input[key]);
    setInvalid(missing);
    if (missing) {
      setError(missing === 'businessIdea' ? 'Escribe tu idea de negocio.' : 'Escribe el objetivo del estudio.');
      form.elements.namedItem(missing).focus();
      return;
    }
    setError('');
    setBusy(true);
    try {
      const fingerprint = JSON.stringify(input);
      if (receipt.current.fingerprint !== fingerprint) receipt.current = { fingerprint, key: crypto.randomUUID() };
      const result = await client.create(input, receipt.current.key);
      created(result);
    } catch (cause) {
      setBusy(false);
      setError(cause instanceof TypeError ? 'No hay conexión. Vuelve a intentarlo.' : cause.message);
    }
  }

  return <main className="dash new-study" onKeyDown={event => {
    if (event.key === 'Escape' && !event.nativeEvent.isComposing && !busy) cancel();
  }}>
    <div className="dash-sky">
      <div inert={busy}>{header}</div>
      <div className="dash-hero new-hero">
        <img src={skyline} alt="" />
        <button aria-label="Volver al panel" onClick={cancel} disabled={busy}>
          <Icon name="arrow" /><span>Volver al panel</span>
        </button>
        <h1 ref={heading} tabIndex={-1}>Nuevo estudio</h1>
      </div>
    </div>
    <form className="new-form" noValidate onSubmit={submit} aria-labelledby="study-data"
      onInput={() => { setError(''); setInvalid(''); }}>
      <h2 id="study-data">Datos del estudio</h2>
      <label className="new-idea">Idea de negocio
        <span className="new-control"><Icon name="store" />
          <input name="businessIdea" required maxLength="500" placeholder="Ej. Cafetería de especialidad"
            aria-invalid={invalid === 'businessIdea'} aria-describedby={invalid === 'businessIdea' ? 'study-error' : undefined}
            disabled={busy} onFocus={() => setTopic('businessIdea')} />
        </span>
      </label>
      <label className="new-objective">Objetivo del estudio
        <textarea name="objective" required maxLength="2000" rows="3"
          placeholder="Ej. Comparar los precios y la oferta de las cafeterías cercanas."
          aria-invalid={invalid === 'objective'} aria-describedby={invalid === 'objective' ? 'study-error' : undefined}
          disabled={busy} onFocus={() => setTopic('objective')} />
      </label>
      <aside className="new-advice" id="study-tip" aria-live="polite" aria-atomic="true">
        <img src={guide + '#' + pose} alt="" />
        <div><h3>{title}</h3><p>{tip}</p></div>
      </aside>
      <label className="new-audience"><span>Público propuesto <span>(opcional)</span></span>
        <span className="new-control"><Icon name="audience" />
          <input name="proposedAudience" maxLength="1000" placeholder="Ej. Estudiantes y profesionales de la zona"
            disabled={busy} onFocus={() => setTopic('proposedAudience')} />
        </span>
      </label>
      <StudyZone explain={() => setTopic('zone')} />
      <div className="new-actions">
        {error && <p id="study-error" role="alert">{error}</p>}
        <button type="button" onClick={cancel} disabled={busy}>Cancelar</button>
        <button className="gold" disabled={busy}>
          {busy ? <span role="status">Guardando…</span> : <>Crear estudio <Icon name="arrow" /></>}
        </button>
      </div>
    </form>
  </main>;
}

NewStudy.propTypes = {
  client: PropTypes.shape({ create: PropTypes.func.isRequired }).isRequired,
  header: PropTypes.node.isRequired, cancel: PropTypes.func.isRequired, created: PropTypes.func.isRequired,
};
