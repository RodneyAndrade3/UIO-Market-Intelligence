import { lazy, Suspense, useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { Icon } from './StudyMap.jsx';
import { displayPoint } from '../models/location.js';
import './new-study.css';
import { LocationPicker } from './LocationPicker.jsx';

const StreetMap = lazy(() => import('./StreetMap.jsx'));

const advice = {
  businessIdea: ['Tu idea de negocio', 'Cuenta qué ofreces y qué distingue a tu cafetería.', 'wave'],
  objective: ['Un buen objetivo', 'Indica qué vas a comparar y en qué zona.', 'point'],
  proposedAudience: ['¿Para quién es?', 'Piensa en quién te compraría y a qué hora.', 'present'],
  pilot: ['Una zona fija', 'Compara solo las cafeterías del radio de prueba.', 'up'],
  zone: ['Tu zona de estudio', 'Marca el lugar de tu negocio y elige hasta dónde quieres comparar.', 'up'],
};

function StudyZone({ explain, point, pilot, choose, usePilot, busy, ownerLocations }) {
  return <section className="new-zone" aria-labelledby="zone-title">
    <h2 id="zone-title"><Icon name="pin" />Zona del estudio</h2>
    {point ? <Suspense fallback={<p>Cargando mapa…</p>}>
      <StreetMap point={point} radius={point.radiusM} />
    </Suspense> : <div className="zone-preview" aria-hidden="true">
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
    </div>}
    {!ownerLocations ? <>
      <strong>Quito · Radio de 500 m</strong>
      <button type="button" disabled={busy} onFocus={explain} aria-controls="study-tip" onClick={() => {
        explain();
        document.getElementById('study-tip').scrollIntoView?.({ block: 'nearest' });
      }}><Icon name="info" />Datos sintéticos de cafeterías</button>
    </> : <>
      <strong>{point ? (point.label || 'Punto en Quito') : pilot ? 'Zona de prueba · Quito' : 'Quito'}</strong>
      {point && <small>{displayPoint(point)} · Radio de {point.radiusM} m</small>}
      {pilot && <small>Datos sintéticos de cafeterías · 500 m</small>}
      <button type="button" className="choose-zone" disabled={busy} onClick={choose} onFocus={explain}>
        <Icon name="pin" />{point ? 'Cambiar ubicación' : 'Elegir ubicación'}
      </button>
      {!point && !pilot && <button type="button" disabled={busy} onClick={usePilot}>Usar zona de prueba</button>}
    </>}
  </section>;
}
StudyZone.propTypes = { ownerLocations: PropTypes.bool, explain: PropTypes.func.isRequired, point: PropTypes.object, pilot: PropTypes.bool,
  choose: PropTypes.func.isRequired, usePilot: PropTypes.func.isRequired, busy: PropTypes.bool.isRequired };

export function NewStudy({ client, header, cancel, created }) {
  const [picking, setPicking] = useState(false);
  const [point, setPoint] = useState(null);
  const [pilot, setPilot] = useState(!client.ownerLocations);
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
  }, [picking]);

  function choose() {
    setTopic('zone');
    setPicking(true);
    setError('');
  }
  function back() {
    if (picking) setPicking(false);
    else cancel();
  }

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
    if (!point && !pilot) return choose();
    if (point) {
      const { latitude, longitude, radiusM } = point;
      input.location = { latitude, longitude, radiusM };
    }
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

  return <main className={picking ? "dash new-study location-page" : "dash new-study"} onKeyDown={event => {
    if (event.key === 'Escape' && !event.nativeEvent.isComposing && !busy) back();
  }}>
    <div className="dash-sky">
      <div inert={busy}>{header}</div>
      <div className="dash-hero new-hero">
        <img src={skyline} alt="" />
        <button aria-label={picking ? 'Volver al estudio' : 'Volver al panel'} onClick={back} disabled={busy}>
          <Icon name="arrow" /><span>{picking ? 'Volver al estudio' : 'Volver al panel'}</span>
        </button>
        <h1 ref={heading} tabIndex={-1}>{picking ? 'Elige la ubicación' : 'Nuevo estudio'}</h1>
      </div>
    </div>
    {picking && <LocationPicker value={point} back={back} confirm={next => {
      setPoint(next);
      setPilot(false);
      setPicking(false);
    }} />}
    <form hidden={picking} className="new-form" noValidate onSubmit={submit} aria-labelledby="study-data"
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
      {!picking && <StudyZone point={point} pilot={pilot} busy={busy} choose={choose} ownerLocations={client.ownerLocations}
        explain={() => setTopic(client.ownerLocations ? 'zone' : 'pilot')}
        usePilot={() => setPilot(true)} />}
      <div className="new-actions">
        {error && <p id="study-error" role="alert">{error}</p>}
        <button type="button" onClick={cancel} disabled={busy}>Cancelar</button>
        <button className="gold" disabled={busy}>
          {busy ? <span role="status">Guardando…</span> : <>{point || pilot ? 'Crear estudio' : 'Continuar'} <Icon name="arrow" /></>}
        </button>
      </div>
    </form>
  </main>;
}

NewStudy.propTypes = {
  client: PropTypes.shape({ ownerLocations: PropTypes.bool, create: PropTypes.func.isRequired }).isRequired,
  header: PropTypes.node.isRequired, cancel: PropTypes.func.isRequired, created: PropTypes.func.isRequired,
};
