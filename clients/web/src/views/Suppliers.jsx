import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import skyline from '../assets/panecillo.png';
import guide from '../assets/guide.svg';
import { Icon } from './StudyMap.jsx';
import { clean, cost, kinds, loadMarket, money, restriction } from '../models/quotes.js';
import { collect } from '../models/collect.js';
import QuoteForm from './QuoteForm.jsx';
import './prices.css';
import './suppliers.css';

function CostPanel({ client, id, quote }) {
  const [products, setProducts] = useState(null);
  const [selected, choose] = useState('');
  const [stats, setStats] = useState(null);
  const [usage, setUsage] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    collect(page => client.prices(id, page, controller.signal), id).then(result => {
      const options = new Map();
      for (const p of result.items) options.set([p.productId, p.quantity, p.unit].join('/'), p);
      if (!controller.signal.aborted) setProducts([...options.values()]);
    }).catch(() => { if (!controller.signal.aborted) setProducts(false); });
    return () => controller.abort();
  }, [client, id]);
  const product = products && products.find(row => row.priceId === selected);
  useEffect(() => {
    if (!product) return;
    const controller = new AbortController();
    client.compare(id, product, 0, controller.signal).then(value => {
      if (value.studyId !== id || value.productId !== product.productId || value.unit !== product.unit || value.currency !== 'USD') {
        throw new Error();
      }
      if (!controller.signal.aborted) setStats(value);
    }).catch(() => { if (!controller.signal.aborted) setStats(false); });
    return () => controller.abort();
  }, [client, id, product]);
  const estimate = cost(quote, usage, product, stats);
  return <section className="price-card estimate">
    <h2>Costo por porción</h2><b>{quote.name} · {quote.input}</b>
    <p>Pedido mínimo de {quote.minimumQuantity} {quote.unit} por {money(quote.amount * quote.minimumQuantity)}.</p>
    <label>Consumo por porción ({quote.unit})<input inputMode="decimal" value={usage}
      onChange={e => setUsage(e.target.value)} placeholder="Cantidad de insumo" /></label>
    {usage && !estimate && <p role="alert">Usa una cantidad mayor que cero, con hasta seis decimales.</p>}
    {estimate && <p>Este insumo cuesta <strong>{money(estimate.perServing)}</strong> por porción.</p>}
    {products?.length ? <label>Producto de venta<select value={selected} onChange={e => {
      choose(e.target.value); setStats(null);
    }}><option value="">Elige la presentación</option>
      {products.map(p => <option key={p.priceId} value={p.priceId}>
        {[p.product, p.category, p.characteristics, p.quantity + ' ' + p.unit].filter(Boolean).join(' · ')}
      </option>)}</select></label> : <p>{products === false ? 'Precios de venta no disponibles.' :
        products ? 'Añade precios de venta desde el estudio para ver la mediana.' : 'Consultando precios…'}</p>}
    {stats === false && <p role="alert">No se pudo consultar la mediana.</p>}
    {stats && stats.n < 2 && <p>Se requieren dos observaciones comparables para mostrar la mediana.</p>}
    {estimate?.retail != null && <p>Mediana de venta de la porción <strong>{money(estimate.retail)}</strong>
      {estimate.retail > 0 && ' · Este insumo representa el ' + (100 * estimate.perServing / estimate.retail).toFixed(1) + '%.'}</p>}
    <small>Simulación temporal de un insumo. Faltan los demás ingredientes, transporte y gastos. No genera pedidos.</small>
  </section>;
}
CostPanel.propTypes = { client: PropTypes.object.isRequired, id: PropTypes.string.isRequired, quote: PropTypes.object.isRequired };

function Quotes({ market, id, client }) {
  const [input, filter] = useState('');
  const [business, search] = useState('');
  const [selection, choose] = useState('');
  const inputs = [...new Map(market.quotes.map(q => [clean(q.input), q.input])).entries()];
  const visible = market.quotes.filter(q => (!input || clean(q.input) === input) &&
    clean(q.name + ' ' + q.location + ' ' + q.coverage).includes(clean(business)));
  const selected = visible.find(q => q.evidenceId === selection);
  const groups = market.comparisons.filter(({ terms }) => !input || clean(terms.input) === input);
  const tip = !market.total ? 'Registra un insumo y sus condiciones de entrega. Si aún no tienes precio, explica qué falta por cotizar.'
    : !selected ? 'Elige una oferta vigente para estimar el costo por porción. Antes de comparar, revisa el pedido mínimo, el pago y la entrega.'
      : 'Calcula el consumo de este insumo en la unidad indicada. Revisa los demás gastos antes de fijar tu precio.';
  return <>
    <section className="price-card supplier-list">
      <div className="quote-filters">
        <label>Insumo<select value={input} onChange={e => { filter(e.target.value); choose(''); }}>
          <option value="">Todos los insumos</option>
          {inputs.map(([key, value]) => <option key={key} value={key}>{value}</option>)}
        </select></label>
        <label>Buscar proveedor<input type="search" placeholder="Nombre, ciudad o cobertura" value={business}
          onChange={e => { search(e.target.value); choose(''); }} /></label>
      </div>
      <h2>{market.total} {market.total === 1 ? 'proveedor' : 'proveedores'} · {visible.length} registros visibles</h2>
      {!visible.length && <p>{market.total ? 'Prueba otro filtro.' : 'Todavía no hay ofertas publicadas en este estudio.'}</p>}
      {visible.map(q => <article key={q.evidenceId} className={q === selected ? 'picked' : ''}>
        <div className="quote-line"><h3>{q.name}</h3><b>{q.amount == null ? 'Por cotizar' : money(q.amount, q.currency) + ' / ' + q.unit}</b></div>
        <p>{q.input} · Mínimo {q.minimumQuantity} {q.unit} · {q.location}</p>
        <p>{q.coverage} · {q.delivery || 'Entrega sin definir'} · {q.conditions || 'Pago sin definir'}</p>
        <small>{q.attribution} · {q.observedOn}{q.validThrough && ' · Hasta ' + q.validThrough}</small>
        <div className="quote-line"><span>{kinds[q.kind]}</span>
          {restriction(q) ? <small>{restriction(q)}</small> : <button className="navy" aria-pressed={selected === q}
            aria-label={'Calcular costo con ' + q.name + ' · ' + q.input} onClick={() => choose(q.evidenceId)}>
            {selected === q ? 'Seleccionado' : 'Calcular costo'}</button>}
        </div>
      </article>)}
    </section>
    <div className="price-summary">
      <aside className="new-advice"><img alt="" src={guide + '#present'} />
        <div><h3>Mi recomendación</h3><p>{tip}</p></div></aside>
      {selected && <CostPanel key={selection} quote={selected} {...{ client, id }} />}
      <section className="price-card offers">
        <h2>Promedios por condiciones</h2>
        <small>Todos los proveedores del estudio para el insumo elegido. El filtro de proveedor solo cambia la lista de ofertas.
          La comparación no identifica las cotizaciones incluidas.</small>
        {!groups.length && <p>No hay observaciones comparables con vigencia confirmada.</p>}
        {groups.map(({ terms: t, count, average }) => <article key={JSON.stringify(t)}>
          <h3>{t.input} · {kinds[t.kind]}</h3>
          <p>{t.coverage} · Mínimo {t.minimumQuantity} {t.unit}</p>
          <p>{t.delivery || 'Entrega sin definir'} · {t.conditions || 'Pago sin definir'}</p>
          <div className="quote-line"><b>{count} {count === 1 ? 'proveedor' : 'proveedores'}</b>
            <strong>{money(average, t.currency)} {t.currency} / {t.unit}</strong></div>
          {count === 1 && <small>Falta otra oferta comparable.</small>}
        </article>)}
      </section>
    </div>
  </>;
}
Quotes.propTypes = { client: PropTypes.object.isRequired, id: PropTypes.string.isRequired, market: PropTypes.object.isRequired };

export default function Suppliers({ client, header, study, scope, back, onPublished }) {
  const [version, reload] = useState(0);
  const [result, setResult] = useState(null);
  const [adding, toggle] = useState(false);
  const [saved, notice] = useState(false);
  const heading = useRef(null);
  const id = study.id;
  useEffect(() => {
    heading.current.focus({ preventScroll: true });
    heading.current.closest('main').scrollIntoView?.();
  }, []);
  useEffect(() => {
    const abort = new AbortController();
    loadMarket(client, id, abort.signal).then(market => {
      if (!abort.signal.aborted) setResult({ market, version });
    }).catch(() => { if (!abort.signal.aborted) setResult({ version }); });
    return () => abort.abort();
  }, [client, id, version]);
  async function save(attempt) {
    await client.publishSupplier(id, scope, attempt);
    onPublished();
    toggle(false);
    notice(true);
    reload(v => v + 1);
  }
  return <main className="dash new-study price-page suppliers" onKeyDown={e => {
    if (e.key === 'Escape' && !adding && e.target.tagName !== 'INPUT') back();
  }}>
    <div className="dash-sky">{header}<div className="dash-hero new-hero">
      <img src={skyline} alt="" />
      <button aria-label="Volver al estudio" onClick={back}><Icon name="arrow" /><span>Volver al estudio</span></button>
      <h1 tabIndex={-1} ref={heading}>Proveedores y cotizaciones</h1>
    </div></div>
    <div className="prices-layout">
      <section className="price-card price-tools">
        <b><Icon name="truck" />{study.businessIdea}</b>
        <button onClick={() => { notice(false); reload(v => v + 1); }}>Actualizar</button>
        <button className="gold" disabled={!result?.market || result.version !== version}
          onClick={() => { toggle(true); notice(false); }}><Icon name="plus" />Registrar oferta</button>
        {study.synthetic && <p className="pilot-note">Datos sintéticos · Solo para práctica</p>}
        {saved && <p role="status">Oferta registrada y publicación confirmada.</p>}
      </section>
      {version !== result?.version ? <p role="status">Consultando proveedores…</p> : result.market
        ? <Quotes key={version} market={result.market} {...{ id, client }} />
        : <p role="alert">No se pudieron consultar los proveedores. Actualiza para volver a intentarlo.</p>}
    </div>
    {adding && <QuoteForm close={() => toggle(false)} save={save} />}
  </main>;
}
Suppliers.propTypes = { client: PropTypes.object.isRequired, header: PropTypes.node, study: PropTypes.object.isRequired,
  onPublished: PropTypes.func.isRequired, scope: PropTypes.object.isRequired, back: PropTypes.func.isRequired };
