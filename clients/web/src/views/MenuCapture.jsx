import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { authorized, blank, csvPrices, findMenu, parseMenu, serialize, today, units, validated } from '../models/menu.js';
import { readPhoto } from '../models/readPhoto.js';
import { useDraftProtection } from './useDraftProtection.jsx';
import { Icon } from './StudyMap.jsx';

const channels = { manual: 'Registro manual', photo: 'Foto con OCR', catalog: 'Menú autorizado', csv: 'Archivo CSV' };
const metadata = { reference: 'Fuente o referencia', attribution: 'Autor o proveedor',
  license: 'Licencia o permiso', approvalReference: 'Referencia de autorización' };

function Product({ row, index, change, remove, locked }) {
  const bind = name => ({ value: row[name], disabled: locked, onChange: e => change(name, e.target.value) });
  return <fieldset className="product-row">
    <legend>Producto {index + 1}</legend>
    <label>Producto<input required maxLength={120} placeholder="Capuchino" {...bind('product')} /></label>
    <label>Presentación<input required maxLength={100} {...bind('presentation')} /></label>
    <label>Cantidad<input required inputMode="decimal" {...bind('quantity')} /></label>
    <label>Unidad<select {...bind('unit')}>{units.map(u =>
      <option key={u} value={u}>{u === 'unit' ? 'Unidad' : u}</option>)}</select></label>
    <label>Precio (USD)<input inputMode="decimal" placeholder="2,50" {...bind('amount')} /></label>
    <label>Impuestos<select {...bind('taxStatus')}>
      <option value="UNKNOWN">Sin confirmar</option><option value="INCLUDED">Incluidos</option>
      <option value="EXCLUDED">No incluidos</option></select></label>
    {!row.amount.trim() && <label className="whole">Motivo si falta el precio
      <input required maxLength={200} {...bind('unknownReason')} /></label>}
    <label className="check-line"><input type="checkbox" disabled={locked} checked={row.promotion}
      onChange={e => change('promotion', e.target.checked)} />Promoción</label>
    <button type="button" onClick={remove}>Quitar producto</button>
  </fieldset>;
}
Product.propTypes = { locked: PropTypes.bool, row: PropTypes.object.isRequired, index: PropTypes.number.isRequired,
  change: PropTypes.func.isRequired, remove: PropTypes.func.isRequired };

export default function MenuCapture({ places, mode, save, close }) {
  const dialog = useRef(null);
  const task = useRef(null);
  const retry = useRef(null);
  const [id, select] = useState(places[0].id);
  const [rows, setRows] = useState(mode === 'manual' ? [blank()] : []);
  const [menu, setMenu] = useState(null);
  const [notice, setNotice] = useState('');
  const [busy, setBusy] = useState('');
  const [checked, confirm] = useState(false);
  const draft = useDraftProtection(close);
  const [sourceVersion, resetSource] = useState(0);
  const place = places.find(p => p.id === id);
  useEffect(() => {
    const element = dialog.current;
    element.showModal();
    return () => { task.current?.abort(); element.close(); };
  }, []);

  async function extract(file) {
    if (busy) return;
    const controller = new AbortController();
    task.current = controller;
    setBusy(mode === 'photo' ? 'Leyendo la imagen en tu dispositivo…' : 'Buscando productos…');
    setNotice('');
    try {
      let nextRows, match = null;
      if (mode === 'catalog') {
        match = await findMenu(place, controller.signal);
        if (!match) return setNotice('No hay un menú autorizado para este local. Usa una foto permitida o registra un precio.');
        nextRows = parseMenu(match.text);
      } else if (mode === 'csv') {
        if (file.size > 5_000_000) throw new Error('El CSV supera 5 MB.');
        nextRows = csvPrices(await file.text(), id);
      } else {
        nextRows = parseMenu(await readPhoto(file, controller.signal));
      }
      if (controller.signal.aborted) return;
      draft.request(() => {
        setRows(nextRows);
        setMenu(match);
        confirm(false);
        resetSource(v => v + 1);
        draft.markDirty();
      });
    } catch (error) {
      setNotice(error.constructor === Error ? error.message : 'No se pudo leer la fuente. Revisa el archivo o usa el registro manual.');
    } finally { setBusy(''); }
  }

  async function submit(event) {
    event.preventDefault();
    if (busy || !checked || !rows.length || draft.confirmation) return;
    const form = Object.fromEntries(new FormData(event.currentTarget));
    setNotice('');
    try {
      const values = validated(rows.map(row => row.amount.trim() ? { ...row, unknownReason: '' } : row), id);
      if (mode === 'catalog') {
        setBusy('Guardando y comprobando el permiso del menú…');
        const current = await findMenu(place, new AbortController().signal);
        if (!authorized(menu, place) || !current || Object.keys(menu).some(k => menu[k] !== current[k])) {
          throw new Error('El menú o sus permisos cambiaron. Consulta otra vez la fuente.');
        }
      }
      if (form.expiry) {
        if (!(Date.parse(form.expiry) > Date.now())) throw new Error('El permiso debe seguir vigente.');
        form.validUntil = new Date(form.expiry).toISOString();
      }
      const data = menu || form;
      if (Object.keys(metadata).some(k => !data[k]?.trim())) throw new Error('Completa los datos de la fuente.');
      const source = {
        details: { method: mode === 'csv' || rows.length > 1 ? 'CSV' : 'MANUAL',
          coverage: channels[mode] + ' · ' + place.name, reference: data.reference.trim(),
          attribution: data.attribution.trim(), license: data.license.trim(),
          observedOn: data.observedOn, acquiredOn: today() },
        rights: { storage: true, display: true, redistribution: true, modelUse: false, revoked: false,
          approvalReference: data.approvalReference.trim(), validUntil: data.validUntil || null },
      };
      const fingerprint = JSON.stringify([values, source]);
      if (retry.current?.fingerprint !== fingerprint) {
        retry.current = { fingerprint, source, rows: values, sourceId: crypto.randomUUID(),
          targetId: crypto.randomUUID(), commandId: crypto.randomUUID() };
      }
      setBusy('Guardando y verificando el recibo…');
      await save(retry.current);
    } catch (error) {
      setNotice(error.message + ' Si ya enviaste los datos, reintenta sin modificarlos.');
    } finally { setBusy(''); }
  }

  function change(index, key, value) {
    setRows(rows.map((row, i) => i === index ? { ...row, [key]: value } : row));
  }

  const saving = busy.startsWith('Guardando');
  return <dialog className="capture" aria-labelledby="capture-title" ref={dialog}
    onCancel={e => { e.preventDefault(); if (!saving) draft.request(); }}>
    <div className="dialog-top"><h2 id="capture-title">{channels[mode]}</h2>
      <button type="button" disabled={saving} aria-label="Cerrar registro" onClick={() => draft.request()}><Icon name="close" /></button></div>
    {draft.confirmation}
    <form hidden={!!draft.confirmation} onSubmit={submit} onChange={e => {
      if (e.target.type === 'file' || e.target.name === 'place') return;
      draft.markDirty();
      if (e.target.name !== 'approved') confirm(false);
    }}>
      <fieldset disabled={!!busy}>
        <label>Local verificado<select name="place" value={id} onChange={e => {
          const next = e.target.value;
          draft.request(() => {
            select(next); setRows(mode === 'manual' ? [blank()] : []); setMenu(null); setNotice(''); confirm(false);
          });
        }}>{places.map(p => <option key={p.id} value={p.id}>{p.name}</option>)}</select></label>
        {mode === 'catalog' && <button type="button" className="navy" onClick={() => extract()}>Consultar menú</button>}
        {mode === 'photo' && <>
          <p>Usa una imagen autorizada. La foto se procesa aquí, sin subirla. Enfoca una columna de precios por vez.</p>
          {['Tomar foto', 'Elegir imagen'].map((label, i) => <label key={label}>{label}
            <input type="file" accept="image/png,image/jpeg,image/webp" capture={i === 0 ? 'environment' : undefined}
              onChange={e => { const file = e.target.files[0]; e.target.value = ''; if (file) extract(file); }} /></label>)}
        </>}
        {mode === 'csv' && <>
          <a href={'data:text/csv;charset=utf-8,' + encodeURIComponent(serialize([]))} download="precios.csv">Descargar plantilla CSV</a>
          <p>Hasta 50 filas en USD para este local. Puedes dejar establishmentId vacío. Usa true o false en promotion e INCLUDED, EXCLUDED o UNKNOWN en taxStatus.</p>
          <label>Elegir CSV<input type="file" accept=".csv,text/csv" onChange={e => {
            const file = e.target.files[0]; e.target.value = ''; if (file) extract(file);
          }} /></label></>}
        {rows.length > 0 && <>
          <h3>Revisa los datos antes de publicar</h3>
          <p>Comprueba que no falten líneas. Para comparar, confirma los impuestos y usa la misma unidad de medida.</p>
          {rows.map((row, index) => <Product key={index} {...{ row, index }} locked={mode === 'catalog'}
            change={(key, value) => change(index, key, value)}
            remove={() => draft.request(() => {
              setRows(rows.filter((_, i) => i !== index));
              if (rows.length === 1) setMenu(null);
              else draft.markDirty();
              confirm(false);
            }, '¿Quieres quitar este producto?')} />)}
        </>}
        {mode !== 'catalog' && (mode === 'manual' || rows.length > 0) && rows.length < 50 &&
          <button type="button" onClick={() => { setRows([...rows, blank()]); confirm(false); }}>+ Añadir producto</button>}
        {rows.length > 0 && <div className="source-form" key={id + sourceVersion}>
          {Object.entries(metadata).map(([name, label]) => <label key={name}>{label}
            <input required name={name} maxLength={512} defaultValue={menu?.[name]} readOnly={!!menu} /></label>)}
          <label>Fecha observada<input type="date" name="observedOn" required max={today()}
            defaultValue={menu?.observedOn || today()} readOnly={!!menu} /></label>
          {menu ? <p>Permiso hasta {menu.validUntil}</p> :
            <label>Vencimiento opcional<input type="datetime-local" name="expiry" /></label>}
          <label className="whole check-line"><input type="checkbox" name="approved" required checked={checked}
            onChange={e => confirm(e.target.checked)} />Revisé cada producto y tengo permiso para guardar, mostrar y compartir estos datos con el servicio de precios. Sin uso para modelos.</label>
        </div>}
      </fieldset>
      {busy && <p role="status">{busy}</p>}
      {notice && <p role="alert">{notice}</p>}
      {!!rows.length && <button className="gold" type="submit" disabled={!checked || !!busy}>Confirmar y publicar</button>}
    </form>
  </dialog>;
}
MenuCapture.propTypes = { places: PropTypes.array.isRequired, mode: PropTypes.string.isRequired,
  save: PropTypes.func.isRequired, close: PropTypes.func.isRequired };
