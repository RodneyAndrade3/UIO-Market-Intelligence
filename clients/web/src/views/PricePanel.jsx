import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { collect } from '../models/collect.js';
import { Icon } from './StudyMap.jsx';
import MenuCapture from './MenuCapture.jsx';
import './prices.css';

const money = value => !Number.isFinite(value) ? '—' : value > 0 && value < 0.01 ? '< $0.01' : '$' + value.toFixed(2);
const metrics = { min: 'Mínimo', median: 'Mediana', mean: 'Promedio', max: 'Máximo' };
const actions = { catalog: 'Buscar menú', photo: 'Escanear menú', csv: 'Importar CSV', manual: 'Registrar precio' };
const reasons = { UNKNOWN_AMOUNT: 'Sin precio', STALE: 'Precio vencido', PROMOTION: 'Promoción',
  TAX_NOT_INCLUDED_OR_UNKNOWN: 'Impuestos sin confirmar o excluidos', INACTIVE_ESTABLISHMENT: 'Local inactivo',
  CURRENCY_MISMATCH: 'Otra moneda' };

function Comparison({ client, study, prices, product, places }) {
  const [stats, setStats] = useState(null);
  useEffect(() => {
    const abort = new AbortController();
    collect(page => client.compare(study.id, product, page, abort.signal), study.id).then(data => {
      if (data.productId !== product.productId || data.unit !== product.unit || data.currency !== 'USD' ||
        data.n !== data.items.filter(item => Number.isFinite(item.normalizedAmount)).length) throw new Error();
      const records = new Map(prices.map(p => [p.priceId, p]));
      const items = data.items.map(item => {
        const row = records.get(item.priceId);
        if (row?.revision !== item.revision || row.productId !== product.productId) throw new Error();
        return { ...item, row, place: places.find(p => p.id === row.establishmentId)?.name || 'Local registrado' };
      });
      if (!abort.signal.aborted) setStats({ ...data, items });
    }).catch(() => { if (!abort.signal.aborted) setStats(false); });
    return () => abort.abort();
  }, [client, study.id, prices, product, places]);
  if (!stats) return <p className="price-card" role="status">{stats === null
    ? 'Comparando precios…' : 'No se pudo comparar. Actualiza los datos y revisa las unidades.'}</p>;
  const quantity = product.quantity;
  const scaled = n => money(n == null ? null : n * quantity);
  const bars = stats.items.filter(item => item.normalizedAmount != null).sort((a,b) => a.normalizedAmount - b.normalizedAmount);
  const other = stats.items.filter(item => item.exclusion);
  const count = new Set(bars.map(item => item.row.establishmentId)).size;
  const tip = count < 2 ? 'Registra precios del mismo producto en al menos dos locales, con impuestos incluidos y sin promociones.'
    : 'La mediana es ' + scaled(stats.median) + '. Antes de fijar tu precio, revisa el tamaño de cada porción y tus costos.';
  return <>
    <section className="price-card price-bars">
      <h2>Precios por local</h2>
      <p>USD por {quantity} {stats.unit === 'unit' ? 'unidad' : stats.unit} · {count} locales · {stats.n} observaciones</p>
      {bars.map(item => <article key={item.priceId}>
        <div><b>{item.place}</b><strong>{scaled(item.normalizedAmount)}</strong></div>
        <svg aria-hidden="true" viewBox="0 0 100 5" preserveAspectRatio="none">
          <rect width="100" height="5" rx="1" fill="#edf3ff" />
          <rect width={100 * item.normalizedAmount / (stats.max || 1)} height="5" rx="1" fill="#174ba2" />
          <rect x={99 * stats.median / (stats.max || 1)} width="1" height="5" fill="#ffbe07" />
        </svg>
        <small>{item.row.attribution} · {item.row.observedOn} · {money(item.row.amount)} / {item.row.presentation}</small>
      </article>)}
      {bars.length > 0 && <b className="median">Mediana {scaled(stats.median)}</b>}
      {other.length > 0 && <details><summary>Fuera del cálculo ({other.length})</summary>
        {other.map(item => <p key={item.priceId}>{item.place} · {reasons[item.exclusion] || 'No comparable'}
          {item.row.unknownReason && ' · ' + item.row.unknownReason} · {item.row.attribution}</p>)}
      </details>}
    </section>
    <div className="price-summary">
      <section className="price-card"><h2>Resumen del mercado</h2>
        <dl>{Object.entries(metrics).map(([key, title]) => <div key={key}>
          <dt>{title}</dt><dd>{scaled(stats[key])}</dd></div>)}</dl>
        {count < 2 && <p>Muestra insuficiente para comparar locales.</p>}
      </section>
      <Advice text={tip} />
    </div>
  </>;
}
Comparison.propTypes = { client: PropTypes.object.isRequired, study: PropTypes.object.isRequired,
  prices: PropTypes.array.isRequired, product: PropTypes.object.isRequired, places: PropTypes.array.isRequired };

function Advice({ text }) {
  return <aside className="new-advice"><img alt="" src={guide + '#point'} />
    <div><h3>Mi recomendación</h3><p>{text}</p></div></aside>;
}
Advice.propTypes = { text: PropTypes.string.isRequired };

export default function PricePanel({ client, header, study, summary, back, backLabel = 'Volver al estudio', onPublished }) {
  const { scope, locations } = summary;
  const [result, setResult] = useState(null);
  const [version, refresh] = useState(0);
  const [selection, select] = useState('');
  const [notice, setNotice] = useState('');
  const [mode, setMode] = useState('');
  const heading = useRef(null);
  const places = locations?.items || [];
  const eligible = places.filter(p => ['ACCEPTED', 'CORRECTED'].includes(p.decision));

  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
  }, []);
  useEffect(() => {
    const abort = new AbortController();
    collect(page => client.prices(study.id, page, abort.signal), study.id).then(page => {
      if (!abort.signal.aborted) setResult({ version, prices: page.items });
    }).catch(() => { if (!abort.signal.aborted) setResult({ version, failed: true }); });
    return () => abort.abort();
  }, [client, study.id, version]);

  async function save(attempt) {
    const receipt = await client.publishPrices(study.id, scope, attempt);
    onPublished();
    select(receipt.items[0].ownerRecordId);
    setMode('');
    setNotice('Publicación confirmada. Precios registrados: ' + receipt.items.length + '.');
    refresh(v => v + 1);
  }

  const ready = result?.version === version;
  const prices = ready ? result.prices : null;
  const product = prices?.find(p => p.priceId === selection) || prices?.[0];
  const options = new Map();
  for (const p of prices || []) {
    const key = [p.productId, p.quantity, p.unit].join('/');
    if (!options.has(key) || p === product) options.set(key, p);
  }
  return <main className="dash new-study price-page" onKeyDown={event => {
    if (!mode && event.key === 'Escape') back();
  }}>
    <div className="dash-sky">{header}<div className="dash-hero new-hero">
      <img src={skyline} alt="" />
      <button aria-label={backLabel} onClick={back}><Icon name="arrow" /><span>{backLabel}</span></button>
      <h1 ref={heading} tabIndex={-1}>Comparación de precios</h1>
    </div></div>
    <div className="prices-layout">
      <section className="price-card price-tools">
        {study.synthetic && <p className="pilot-note">Datos sintéticos · Solo para práctica</p>}
        {product && <label>Producto<select value={product.priceId} onChange={e => select(e.target.value)}>
          {[...options.values()].map(p => <option key={p.priceId} value={p.priceId}>
            {[p.product, p.category, p.characteristics, p.quantity + ' ' + (p.unit === 'unit' ? 'unidad' : p.unit)].filter(Boolean).join(' · ')}
          </option>)}</select></label>}
        {Object.entries(actions).filter(([key]) => key !== 'catalog' || import.meta.env.VITE_MENU_CATALOG_URL).map(([key, label]) => <button key={key} className={key === 'manual' ? 'gold' : ''}
          disabled={!eligible.length || !prices} onClick={() => setMode(key)}>{label}</button>)}
        <button aria-label="Actualizar precios" onClick={() => refresh(v => v + 1)}>Actualizar</button>
        {!locations ? <p role="alert">No se pudieron consultar los locales. Vuelve al estudio para actualizar.</p>
          : !eligible.length && <p>Valida un local en el estudio antes de registrar precios.</p>}
        {locations?.truncated && <p>Lista parcial de locales disponibles.</p>}
        {notice && <p role="status">{notice}</p>}
      </section>
      {!ready ? <p role="status">Consultando precios…</p> : product
        ? <Comparison key={version + product.priceId} {...{ client, study, prices, product, places }} />
        : <><section className="price-card price-bars"><h2>Precios del estudio</h2>
          {result.failed ? <p role="alert">El servicio de precios no está disponible. Actualiza para volver a intentarlo.</p>
            : <p>Todavía no hay precios publicados en este estudio.</p>}</section>
          <Advice text="Registra un precio o toma una foto autorizada del menú. Revisa los precios y las porciones antes de publicarlos." /></>}
    </div>
    {mode && <MenuCapture places={eligible} mode={mode} save={save} close={() => setMode('')} />}
  </main>;
}
PricePanel.propTypes = { client: PropTypes.object.isRequired, header: PropTypes.node,
  study: PropTypes.object.isRequired, backLabel: PropTypes.string, onPublished: PropTypes.func.isRequired,
  summary: PropTypes.object.isRequired, back: PropTypes.func.isRequired };
