import { lazy, Suspense, useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import guide from '../assets/guide.svg';
import { displayPoint, findAddresses, initialPoint, inQuito, pointFromText } from '../models/location.js';
import { Icon } from './StudyMap.jsx';
import './location-picker.css';

const StreetMap = lazy(() => import('./StreetMap.jsx'));

export function LocationPicker({ value, back, confirm }) {
  const [point, setPoint] = useState(value || initialPoint);
  const [radius, setRadius] = useState(value?.radiusM || 500);
  const [query, setQuery] = useState('');
  const [results, setResults] = useState([]);
  const [message, setMessage] = useState('');
  const [busy, setBusy] = useState(false);
  const pending = useRef(null);
  const tip = radius < 400 ? 'Un radio pequeño te ayuda a comparar los locales de tu cuadra.'
    : radius <= 1000 ? 'Compara cafeterías cercanas. El radio mide distancia en línea recta.'
      : 'Con un radio amplio puedes comparar varios barrios. Revisa si tienen un público similar.';

  useEffect(() => () => pending.current?.abort(), []);
  function clear(text) {
    pending.current?.abort();
    pending.current = null;
    setBusy(false);
    setQuery(text);
    setResults([]);
    setMessage('');
  }
  function choose(next) {
    clear('');
    setPoint(next);
  }
  async function search(event) {
    event.preventDefault();
    if (busy || !query.trim()) return;
    clear(query);
    const coordinates = pointFromText(query);
    if (coordinates) {
      if (inQuito(coordinates)) choose(coordinates);
      else setMessage('Usa latitud y longitud dentro de la zona de Quito.');
      return;
    }
    const request = new AbortController();
    pending.current = request;
    setBusy(true);
    const timeout = setTimeout(() => request.abort('timeout'), 9000);
    try {
      const options = await findAddresses(query.trim(), request.signal);
      if (request.signal.aborted) return;
      setResults(options);
      if (!options.length) setMessage('Sin coincidencias. Prueba otra dirección o marca el punto en el mapa.');
    } catch {
      if (pending.current === request && (!request.signal.aborted || request.signal.reason === 'timeout')) {
        setMessage('No se pudo buscar. Pega latitud, longitud o selecciona el punto en el mapa.');
      }
    } finally {
      clearTimeout(timeout);
      if (pending.current === request) setBusy(false);
    }
  }

  return <div className="location-layout">
    <section className="location-surface location-search" aria-label="Buscar en Quito">
      <form role="search" onSubmit={search}>
        <input type="search" aria-label="Dirección o coordenadas" maxLength={160}
          value={query} onChange={event => clear(event.target.value)}
          placeholder="Dirección o latitud, longitud" autoComplete="off" />
        <button className="navy" disabled={busy || !query.trim()}>Buscar</button>
      </form>
      {(busy || message) && <p role="status">{busy ? 'Buscando en Quito…' : message}</p>}
      {results.length > 0 && <div className="location-results" aria-label="Resultados de búsqueda">
        {results.map(row => <button key={row.latitude + ',' + row.longitude} onClick={() => choose(row)}>
          <Icon name="pin" />{row.label}</button>)}
      </div>}
      <Suspense fallback={<p role="status">Cargando mapa…</p>}>
        <StreetMap point={point} radius={radius} onPick={choose} />
      </Suspense>
      <p><Icon name="info" />Toca el mapa o arrastra el marcador para ajustar el punto.</p>
      <small>Photon recibe la dirección que buscas. OpenStreetMap muestra las calles de la zona.</small>
    </section>
    <section className="location-surface location-settings">
      <h2><Icon name="pin" />Zona seleccionada</h2>
      <div aria-live="polite">
        <strong>{point.label || 'Punto seleccionado en Quito'}</strong>
        <p>{displayPoint(point)}</p>
      </div>
      <label htmlFor="study-radius">Radio de análisis <output htmlFor="study-radius">{radius} m</output></label>
      <input type="range" id="study-radius" min="100" max="3000" step="1" value={radius}
        style={{ '--progress': ((radius - 100) / 2900 * 100) + '%' }}
        aria-valuetext={radius + ' metros'} onChange={event => setRadius(Number(event.target.value))} />
      <div className="radius-ends"><span>100 m</span><span>3 km</span></div>
    </section>
    <aside className="new-advice">
      <img alt="" src={guide + (radius > 1000 ? '#point' : '#present')} />
      <div><h3>Consejo para tu cafetería</h3><p>{tip}</p></div>
    </aside>
    <div className="location-surface location-actions">
      {query.trim() && <p>Elige un resultado o borra la búsqueda para confirmar el marcador.</p>}
      <button onClick={back}>Volver</button>
      <button className="gold" disabled={busy || Boolean(query.trim())}
        onClick={() => confirm({ ...point, radiusM: radius })}>Confirmar ubicación <Icon name="arrow" /></button>
    </div>
  </div>;
}
LocationPicker.propTypes = { value: PropTypes.object, back: PropTypes.func.isRequired, confirm: PropTypes.func.isRequired };
