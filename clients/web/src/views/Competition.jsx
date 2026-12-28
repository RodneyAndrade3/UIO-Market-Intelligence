import { lazy, Suspense, useEffect, useMemo, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { adviceFor, categories, competitionRows, coverageMessage, distanceText } from '../models/competition.js';
import { CompetitionDialog } from './CompetitionDialog.jsx';
import { Icon } from './StudyMap.jsx';
import './competition.css';

const PricePanel = lazy(() => import('./PricePanel.jsx'));
const StreetMap = lazy(() => import('./StreetMap.jsx'));

export default function Competition({ client, header, study, summary, discovery, onDiscovery, onPlaces, back, pricesEnabled, onPublished }) {
  const { scope, locations } = summary;
  const [context, setContext] = useState(false);
  const [filtering, setFiltering] = useState(false);
  const [query, setQuery] = useState('');
  const [category, setCategory] = useState('');
  const [dialog, setDialog] = useState(null);
  const [status, setStatus] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const heading = useRef(null);
  const key = useRef(null);
  const rows = useMemo(() => competitionRows(scope, locations, discovery), [scope, locations, discovery]);
  const visible = useMemo(() => rows.filter(row => (row.kind === 'CONTEXT') === context &&
    (!category || category === row.category) && row.name.toLowerCase().includes(query.toLowerCase().trim())),
  [rows, category, query, context]);

  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
  }, []);

  function showContext(next) {
    setCategory('');
    setQuery('');
    setContext(next);
  }

  async function discover() {
    if (busy) return;
    setBusy(true);
    setStatus('');
    setError('');
    key.current ??= crypto.randomUUID();
    try {
      const result = await client.discover(study.id, scope, key.current);
      key.current = null;
      const latest = await client.places(study.id).catch(() => null);
      onDiscovery(result);
      onPlaces(latest);
      showContext(false);
      setFiltering(false);
    } catch (cause) {
      setError(cause instanceof TypeError ? 'Sin conexión. Reintenta la consulta.' : cause.message);
    } finally { setBusy(false); }
  }

  function saved(place) {
    const removed = place.decision === 'REJECTED';
    if (place.category === scope.activityCode) {
      const items = (locations?.items || []).filter(row => row.id !== place.id);
      if (!removed) items.push(place);
      onPlaces({ items, truncated: !locations || locations.truncated });
      showContext(false);
    }
    if (discovery && removed) onDiscovery({ ...discovery,
      matches: discovery.matches.filter(m => m.establishmentId !== place.id) });
    setStatus(removed ? 'Local descartado.' : place.decision === 'PENDING' ? 'Local agregado. Pendiente de revisión.' : 'Revisión guardada.');
    setDialog(null);
  }

  if (pricesEnabled && dialog === 'prices') return <Suspense fallback={<p role="status">Cargando precios…</p>}>
    <PricePanel {...{ client, header, study, summary, onPublished }} backLabel="Volver a competencia"
      back={() => setDialog(null)} />
  </Suspense>;

  const count = visible.length;
  const title = context ? (count === 1 ? 'lugar de interés' : 'lugares de interés')
    : (count === 1 ? 'cafetería' : 'cafeterías');
  const source = discovery?.source;
  const synthetic = study.synthetic || scope.synthetic || source?.synthetic;
  const tip = synthetic
    ? 'Practica con los registros de prueba. Los puntos del piloto no representan negocios ni demanda reales.'
    : adviceFor(visible, context, discovery);
  return <main className="dash new-study competition" onKeyDown={event => {
    if (event.key === 'Escape' && !event.nativeEvent.isComposing && !busy && !dialog) back();
  }}>
    <div className="dash-sky">
      <div inert={busy}>{header}</div>
      <div className="dash-hero new-hero">
        <img src={skyline} alt="" />
        <button aria-label="Volver al estudio" onClick={back} disabled={busy}>
          <Icon name="arrow" /><span>Volver al estudio</span>
        </button>
        <h1 ref={heading} tabIndex={-1}>Análisis de competencia</h1>
      </div>
    </div>
    <div className="competition-layout" inert={busy}>
      <section className="location-surface area-map" aria-label="Zona del estudio">
        <h2><Icon name="pin" />Quito <span>{scope.maxRadiusM} m</span></h2>
        {synthetic && <strong className="pilot-note">Datos sintéticos · Solo para práctica</strong>}
        <Suspense fallback={<p>Cargando mapa…</p>}>
          <StreetMap point={scope.center} radius={scope.maxRadiusM} places={visible} onSelect={setDialog}
            streets={client.ownerLocations && !study.synthetic && !scope.synthetic} />
        </Suspense>
        <div className="map-key"><span>Centro del estudio</span><span>{context ? 'Entorno' : 'Competencia'}</span></div>
        <div className="source-details">
          <small role="status">{busy ? 'Buscando en la zona…' : coverageMessage(discovery)}</small>
          {source && <details><summary>{source.synthetic ? 'Fuente sintética' : 'Fuente del estudio'}</summary>
            <small>{source.attribution} · {source.license}</small>
          </details>}
        </div>
      </section>
      <section className="location-surface nearby" aria-label="Resultados">
        <div className="nearby-head">
          <h2 aria-live="polite">{locations || discovery ? count + ' ' + title : 'Resultados'}</h2>
          <button aria-label="Filtrar resultados" aria-expanded={filtering} onClick={() => setFiltering(!filtering)}>
            <Icon name="filter" /></button>
        </div>
        <div className="nearby-tabs">
          <button aria-pressed={!context} onClick={() => showContext(false)}>Competencia</button>
          <button aria-pressed={context} onClick={() => showContext(true)}>Entorno</button>
        </div>
        {filtering && <div className="nearby-filter">
          <input type="search" placeholder="Buscar por nombre" aria-label="Filtrar por nombre"
            value={query} onChange={event => setQuery(event.target.value)} />
          {context && <select value={category} aria-label="Tipo de lugar" onChange={event => setCategory(event.target.value)}>
            <option value="">Todos los tipos</option>
            {Object.entries(categories).filter(([key]) => rows.some(row => row.kind === 'CONTEXT' && row.category === key)).map(([key, label]) =>
              <option key={key} value={key}>{label}</option>)}
          </select>}
        </div>}
        {(query || category) && <button onClick={() => showContext(context)}>Quitar filtros <Icon name="close" /></button>}
        {(!locations || locations.truncated) && <p role="status">{locations
          ? 'Lista parcial. Hay más registros en el estudio.' : 'No se pudo actualizar la lista guardada.'}</p>}
        <div className="nearby-list">
          {visible.map((row, i) => <button className="competition-row" key={row.id}
            aria-label={'Ver ' + row.name} onClick={() => setDialog(row)}>
            <span>{i + 1}</span><strong>{row.name}{context && <small>{categories[row.category]}</small>}</strong>
            <span>{distanceText(row)}</span><Icon name="arrow" />
          </button>)}
        </div>
        {!count && <p>{query || category ? 'Sin coincidencias para este filtro.' : context && !discovery
          ? 'Busca competidores para consultar también el entorno.' : 'Sin registros en esta vista.'}</p>}
        {status && <p role="status">{status}</p>}
        {error && <p role="alert">{error}</p>}
        <div className="competition-tools">
          <button className="navy" disabled={busy} aria-describedby="query-limit" onClick={discover}>
            Buscar competidores</button>
          <button disabled={busy} onClick={() => setDialog('add')}><Icon name="plus" />Agregar local</button>
          {pricesEnabled && <button className="gold" disabled={busy} onClick={() => setDialog('prices')}>
            Comparar precios <Icon name="arrow" /></button>}
        </div>
        <small id="query-limit">Cada búsqueda consume una consulta del cupo diario.</small>
      </section>
      <aside className="new-advice">
        <img alt="" src={guide + (context ? '#point' : '#present')} />
        <div><h3>Mi recomendación</h3><p>{tip}</p></div>
      </aside>
    </div>
    {dialog && <CompetitionDialog {...{ dialog, study, client, scope, synthetic, saved }} close={() => setDialog(null)} />}
  </main>;
}

Competition.propTypes = {
  client: PropTypes.object.isRequired, header: PropTypes.node, study: PropTypes.object.isRequired,
  summary: PropTypes.object.isRequired, discovery: PropTypes.object, onDiscovery: PropTypes.func.isRequired,
  pricesEnabled: PropTypes.bool, onPublished: PropTypes.func,
  onPlaces: PropTypes.func.isRequired, back: PropTypes.func.isRequired,
};
