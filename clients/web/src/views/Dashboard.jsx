import { lazy, Suspense, useEffect, useRef, useState } from 'react';
import { flushSync } from 'react-dom';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import logo from '../assets/uio-logo.png';
import guide from '../assets/guide.svg';
import { dashboardData } from '../models/studyClient.js';
import { Icon, StudyMap } from './StudyMap.jsx';
import { StudyActions } from './StudyActions.jsx';
import './dashboard.css';
import { AuditLookup } from './AuditLookup.jsx';
import { NewStudy } from './NewStudy.jsx';

const Reports = lazy(() => import('./Reports.jsx'));
const Gaps = lazy(() => import('./Gaps.jsx'));
const Surveys = lazy(() => import('./Surveys.jsx'));
const Suppliers = lazy(() => import('./Suppliers.jsx'));
const PricePanel = lazy(() => import('./PricePanel.jsx'));
const Competition = lazy(() => import('./Competition.jsx'));

const links = [['home', 'Inicio'], ['studies', 'Mis estudios'], ['pin', 'Mapa'], ['chart', 'Informes']];

export function Dashboard({ client, owner, signOut }) {
  const [page, setPage] = useState({ rows: [], loading: owner, more: false });
  const [offset, setOffset] = useState(0);
  const [version, setVersion] = useState(0);
  const [selected, setSelected] = useState('');
  const [modal, setModal] = useState('');
  const [analysis, setAnalysis] = useState(null);
  const [view, setView] = useState('home');
  const [data, setData] = useState(null);
  const top = useRef(null);
  const list = useRef(null);
  const last = useRef(null);
  const pending = useRef(null);
  const newButton = useRef(null);
  const study = page.rows.find(row => row.id === selected) ?? page.rows[0];
  const id = study?.id;
  const summary = data?.id === id && data?.version === version ? data.summary : null;
  const info = dashboardData(summary || {});
  const name = client.displayName;
  const initials = name?.split(/\s+/).slice(0, 2).map(word => word[0]).join('').toUpperCase();

  useEffect(() => {
    if (!owner) return;
    const abort = new AbortController();
    client.list(offset, abort.signal).then(result => {
      if (abort.signal.aborted) return;
      setPage(prev => {
        const rows = offset ? [...prev.rows, ...result.studies] : result.studies;
        return { rows: [...new Map(rows.map(row => [row.id, row])).values()], more: result.hasMore };
      });
    }).catch(() => {
      if (!abort.signal.aborted) setPage(prev => ({ ...prev, error: true, loading: false }));
    });
    return () => abort.abort();
  }, [client, offset, owner, version]);

  useEffect(() => {
    if (!id) return;
    const abort = new AbortController();
    client.summary(id, abort.signal).then(result => {
      if (!abort.signal.aborted) setData({ id, version, summary: result });
    });
    return () => abort.abort();
  }, [id, client, version]);

  function refresh(created) {
    if (created) {
      setSelected(created.id);
      setPage(prev => ({ ...prev, rows: [created, ...prev.rows] }));
    }
    setModal('');
    setOffset(0);
    setVersion(prev => prev + 1);
    setView('home');
    last.current?.scrollIntoView?.({ block: 'nearest' });
  }
  const commercial = modal === 'prices' || modal === 'suppliers';
  const studyView = modal === 'new' || modal === 'competition' || modal === 'surveys' || modal === 'gaps' || modal === 'reports' || commercial;
  const pilot = owner && study?.synthetic && study.state === 'Draft' && info.scope?.maxRadiusM === 500 &&
    info.scope.synthetic === true && info.scope.studyId === id && info.scope.activityCode === 'cafeteria' &&
    info.scope.revision?.scopeReference === 'synthetic:quito-pilot' && info.scope.revision.scopeVersion === 1;
  const selectedArea = owner && study?.synthetic === false && study.state === 'Draft' &&
    info.scope?.synthetic === false && info.scope.studyId === id && info.scope.activityCode === 'cafeteria' &&
    info.scope.revision?.scopeReference === 'owner:quito' && info.scope.revision.scopeVersion === 1 &&
    Number.isInteger(info.scope.maxRadiusM) && info.scope.maxRadiusM >= 100 && info.scope.maxRadiusM <= 3000;
  const marketEnabled = pilot || selectedArea;
  async function updateEvidence() {
    const { evidence } = await client.summary(id);
    setData(prev => prev?.id === id && prev.version === version
      ? { ...prev, summary: { ...prev.summary, evidence } } : prev);
  }
  function navigate(where) {
    // Restore the dashboard before scrolling to one of its sections.
    if (studyView) flushSync(() => setModal(''));
    if (where === 'home') top.current.scrollIntoView();
    else if (where === 'studies') list.current.scrollIntoView();
    else if (where === 'bell') pending.current.scrollIntoView({ block: 'center' });
    else { setModal(where); return; }
    setView(where);
  }

  const active = studyView ? 'studies' : view;
  const header = <header className="dash-bar">
        <span className="dash-logo"><img src={logo} alt="UIO Market Intelligence" />
          <img src={logo} className="sign-in__brand-lettering" alt="" /></span>
        <nav aria-label="Principal">
          {links.map(([icon, text]) => <button key={icon} aria-current={icon === active ? 'page' : undefined}
            disabled={!study && ['pin', 'chart'].includes(icon)} onClick={() => navigate(icon)}>
            <Icon name={icon} />{text}</button>)}
        </nav>
        <div className="dash-account">
          {owner && <button aria-label="Ver pendientes" onClick={() => navigate('bell')}><Icon name="bell" />
            {info.tasks.length > 0 && <i />}</button>}
          <span className="dash-avatar" aria-hidden="true">{initials || <Icon name="person" />}</span>
          <span className="dash-name">{name || 'Mi cuenta'}</span>
          <button title="Cerrar sesión" aria-label="Cerrar sesión" onClick={signOut}><Icon name="exit" /></button>
        </div>
      </header>;

  if (modal === 'reports' && pilot) {
    return <Suspense fallback={<p role="status">Cargando informes…</p>}>
      <Reports key={id} {...{ client, header, study }} scope={info.scope} back={() => {
        flushSync(() => setModal(''));
        last.current?.focus();
      }} />
    </Suspense>;
  }

  if (modal === 'gaps' && pilot) {
    return <Suspense fallback={<p role="status">Cargando análisis…</p>}>
      <Gaps key={id} {...{ client, header, study }} scope={info.scope} back={() => {
        flushSync(() => setModal(''));
        last.current?.focus();
      }} />
    </Suspense>;
  }

  if (modal === 'surveys' && marketEnabled) {
    return <Suspense fallback={<p role="status">Cargando encuestas…</p>}>
      <Surveys key={id} {...{ client, header, study }} scope={info.scope} back={() => {
        flushSync(() => setModal(''));
        last.current?.focus();
      }} />
    </Suspense>;
  }

  if (commercial && marketEnabled) {
    const Panel = modal === 'prices' ? PricePanel : Suppliers;
    return <Suspense fallback={<p role="status">Cargando datos…</p>}>
      <Panel key={id} {...{ client, header, study, summary }} scope={info.scope} onPublished={updateEvidence} back={() => {
        flushSync(() => setModal(''));
        last.current?.focus();
      }} />
    </Suspense>;
  }

  if (modal === 'competition' && study && info.scope) {
    return <Suspense fallback={<p role="status">Cargando análisis…</p>}>
      <Competition key={id} {...{ client, header, study, summary }}
        pricesEnabled={marketEnabled} onPublished={updateEvidence}
        discovery={analysis?.studyId === id ? analysis : null}
        onDiscovery={setAnalysis}
        onPlaces={locations => setData({ id, version, summary: { ...summary, locations } })}
        back={() => {
          flushSync(() => setModal(''));
          last.current?.focus();
        }} />
    </Suspense>;
  }

  if (modal === 'new' && owner) return <NewStudy client={client} header={header}
    cancel={() => {
      flushSync(() => setModal(''));
      newButton.current?.focus();
    }}
    created={row => {
      flushSync(() => refresh(row));
      last.current?.focus();
    }} />;

  return <main className="dash" ref={top}>
    <div className="dash-sky">
      {header}
      <div className="dash-hero">
        <img src={skyline} alt="" />
        <div>
          <h1>Hola{name && ', ' + name.split(/\s+/)[0]} <Icon name="sun" /></h1>
          <p>Continúa tu investigación de mercado en Quito.</p>
          {owner && <button ref={newButton} className="gold" aria-label="Nuevo estudio" onClick={() => setModal('new')}>
            <Icon name="plus" />Nuevo estudio</button>}
        </div>
      </div>
    </div>
    <div className="dash-content">
      <AuditLookup api={client.audit} />
      {page.error && <div className="notice" role="alert">No se pudieron actualizar tus estudios.
        <button onClick={() => refresh()}>Reintentar</button></div>}
      {study && <section className="current-study" ref={last} tabIndex={-1} aria-label="Estudio seleccionado">
        <div className="study-heading">
          <small>{id === page.rows[0]?.id ? 'Último estudio' : 'Estudio seleccionado'}</small>
          <h2>{study.businessIdea}</h2>
          <p><Icon name="pin" />Quito{study.synthetic && ' · Datos sintéticos'}
            {info.scope && ' · Radio de ' + info.scope.maxRadiusM + ' m'}</p>
        </div>
        <button className="map-preview" aria-label="Ampliar mapa" onClick={() => setModal('pin')}>
          <StudyMap info={info} loading={!summary} /><span><Icon name="expand" /></span>
        </button>
        <dl className="metrics">{info.metrics.map(([value, label]) =>
          <div key={label}><dt>{label}</dt><dd>{value ?? '—'}</dd></div>)}</dl>
        <button className="navy resume" onClick={() => setModal('continue')}>Continuar estudio <Icon name="arrow" /></button>
      </section>}
      {owner && <section ref={pending} className="dash-guide" aria-live="polite">
        <img src={guide} alt="" />
        <div>
          <h2>{study ? 'Para completar tu estudio' : page.loading ? 'Cargando tus estudios…'
            : page.error ? 'No pudimos consultar tus pendientes' : 'Comienza tu primer estudio'}</h2>
          {!study && !page.loading && !page.error && <p>Selecciona «Nuevo estudio» para definir tu idea y tu objetivo.</p>}
          {study && !summary && <p>Consultando los pendientes…</p>}
          {summary && <>
            {info.partial && <p>Faltan datos de {[
              !info.scope && 'la zona', !info.places && 'competencia', !summary.evidence && 'evidencias',
            ].filter(Boolean).join(' y ')}. <button onClick={() => refresh()}>Reintentar</button></p>}
            {info.truncated && <p>Vista parcial. Se muestran hasta 100 registros por fuente.</p>}
            <div className="task-list">
              {info.tasks.map(task => <button key={task.icon} onClick={() => setModal(task.icon)}>
                <Icon name={task.icon} />{task.label}<Icon name="arrow" /></button>)}
              {study.synthetic && info.places?.length === 0 && info.scope && <button onClick={() => setModal('continue')}>
                <Icon name="store" />Buscar competidores <Icon name="arrow" /></button>}
              {info.scope && <button onClick={() => setModal('competition')}>
                <Icon name="store" />Análisis de competencia <Icon name="arrow" /></button>}
              {marketEnabled && <button onClick={() => setModal('prices')}>
                <Icon name="tag" />Comparar precios<Icon name="arrow" /></button>}
              {marketEnabled && <button onClick={() => setModal('suppliers')}>
                <Icon name="truck" />Proveedores y cotizaciones<Icon name="arrow" /></button>}
              {marketEnabled && <button onClick={() => setModal('surveys')}>
                <Icon name="audience" />Encuestas<Icon name="arrow" /></button>}
              {pilot && <button onClick={() => setModal('gaps')}>
                <Icon name="chart" />Brechas de información<Icon name="arrow" /></button>}
              {pilot && <button onClick={() => setModal('reports')}>
                <Icon name="chart" />Informe privado<Icon name="arrow" /></button>}
            </div>
            {!info.partial && !info.truncated && !info.tasks.length && info.places.length > 0 && <p>No tienes revisiones pendientes en esta vista.</p>}
          </>}
        </div>
      </section>}
      <section ref={list} className="study-list" aria-labelledby="studies-title">
        <div><h2 id="studies-title">Mis estudios</h2>
          {study && <button onClick={() => setModal('all')}>Ver todos <Icon name="arrow" /></button>}
        </div>
        {!owner && <p>Esta cuenta no tiene el rol necesario para crear o consultar estudios.</p>}
        {!study && owner && !page.loading && !page.error && <p>Aún no has creado estudios.</p>}
        <div className="study-cards">{page.rows.slice(0, 3).map(row => <button key={row.id} onClick={() => {
          setSelected(row.id); setView('home'); last.current.scrollIntoView({ block: 'center' });
        }}>
          <span><Icon name="coffee" /></span>
          <strong>{row.businessIdea}</strong>
          <span><Icon name="pin" /> Quito · {new Date(row.createdAt).toLocaleDateString('es-EC')}</span>
          <small>{row.state === 'Draft' ? 'Borrador' : row.state}</small>
        </button>)}</div>
      </section>
    </div>
    {modal && <StudyActions key={modal} {...{ client, modal, study, info, page, refresh }} close={() => setModal('')}
      analyze={() => setModal('competition')} choose={row => { setSelected(row.id); setModal(''); navigate('home'); }}
      loadMore={() => { setPage(prev => ({ ...prev, loading: true })); setOffset(offset + 50); }} />}
  </main>;
}

Dashboard.propTypes = { client: PropTypes.object.isRequired, owner: PropTypes.bool.isRequired, signOut: PropTypes.func.isRequired };
