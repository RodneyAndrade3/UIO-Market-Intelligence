import { useEffect, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import { today, units } from '../models/menu.js';
import { proposal } from '../models/quotes.js';
import { useDraftProtection } from './useDraftProtection.jsx';
import { Icon } from './StudyMap.jsx';

export default function QuoteForm({ close, save }) {
  const dialog = useRef(null);
  const draft = useDraftProtection(close);
  const retry = useRef(null);
  const [busy, setBusy] = useState(false);
  const [approved, approve] = useState(false);
  const [error, setError] = useState('');
  const [amount, setAmount] = useState('');
  useEffect(() => {
    const el = dialog.current;
    el.showModal();
    return () => el.close();
  }, []);

  async function submit(event) {
    event.preventDefault();
    if (!approved || busy || draft.confirmation) return;
    setError('');
    try {
      const value = proposal(Object.fromEntries(new FormData(event.currentTarget)), today());
      const fingerprint = JSON.stringify(value);
      if (retry.current?.fingerprint !== fingerprint) {
        retry.current = { fingerprint, ...value, sourceId: crypto.randomUUID(), commandId: crypto.randomUUID(),
          targetId: crypto.randomUUID() };
      }
      setBusy(true);
      await save(retry.current);
    } catch (cause) {
      setError(cause.message + (retry.current ? ' Si ya enviaste los datos, reintenta sin modificarlos.' : ''));
    } finally { setBusy(false); }
  }

  function input(name, label, props = {}) {
    return <label>{label}<input name={name} maxLength={180} required {...props} /></label>;
  }

  return <dialog className="capture" ref={dialog} aria-labelledby="quote-title"
    onCancel={e => { e.preventDefault(); if (!busy) draft.request(); }}>
    <div className="dialog-top"><h2 id="quote-title">Registrar oferta</h2>
      <button aria-label="Cerrar registro" disabled={busy} onClick={() => draft.request()}><Icon name="close" /></button></div>
    {draft.confirmation}
    <form hidden={!!draft.confirmation} onSubmit={submit} onChange={e => {
      draft.markDirty();
      if (e.target.name !== 'approved') approve(false);
    }}>
      <fieldset disabled={busy}>
        <h3>Proveedor e insumo</h3>
        <div className="source-form">
          {input('name', 'Nombre del proveedor')}{input('input', 'Insumo', { placeholder: 'Café en grano' })}
          {input('location', 'Ubicación')}{input('coverage', 'Cobertura')}
          {input('contactReference', 'Contacto opcional', { required: false, placeholder: 'contact:UUID' })}
          {input('observedOn', 'Fecha observada', { type: 'date', max: today(), defaultValue: today() })}
        </div>
        <p>Usa referencias de tus registros privados. Omite nombres de personas, teléfonos y correos.</p>
        <h3>Condiciones comerciales</h3>
        <div className="source-form">
          {input('minimumQuantity', 'Pedido mínimo', { inputMode: 'decimal', defaultValue: '1' })}
          <label>Unidad<select name="unit" defaultValue="kg">{units.map(u =>
            <option key={u} value={u}>{u === 'unit' ? 'Unidad' : u}</option>)}</select></label>
          {input('amount', 'Precio por unidad (USD)', { required: false, inputMode: 'decimal', placeholder: 'Por cotizar',
            value: amount, onChange: e => setAmount(e.target.value) })}
          <label hidden={!amount.trim()}>Confirmación opcional<input name="confirmationReference"
            disabled={!amount.trim()} placeholder="quote:UUID" maxLength={180} /></label>
          <label hidden={!!amount.trim()}>Motivo del precio pendiente<input name="unknownReason"
            disabled={!!amount.trim()} required maxLength={180} /></label>
          {input('validThrough', 'Vigente hasta', { type: 'date', required: false })}
          {input('delivery', 'Entrega', { required: false })}{input('conditions', 'Condiciones de pago', { required: false })}
        </div>
        <p>Sin una referencia de confirmación, el precio se registra como oferta. Para comparar se necesita vigencia.</p>
        <h3>Fuente y autorización</h3>
        <div className="source-form">
          {input('reference', 'Fuente')}{input('attribution', 'Atribución')}{input('license', 'Permiso o licencia')}
          {input('approvalReference', 'Referencia de autorización')}
          {input('expires', 'Vencimiento del permiso (opcional)', { type: 'datetime-local', required: false })}
        </div>
        <label className="check-line"><input required name="approved" type="checkbox" checked={approved}
          onChange={e => approve(e.target.checked)} />Revisé los datos y tengo permiso para guardarlos, mostrarlos y
          compartirlos con el servicio de proveedores. Sin uso para modelos.</label>
      </fieldset>
      {error && <p role="alert">{error}</p>}
      <button type="submit" className="gold" disabled={!approved || busy}>{busy ? 'Verificando recibo…' : 'Confirmar y publicar'}</button>
    </form>
  </dialog>;
}
QuoteForm.propTypes = { close: PropTypes.func.isRequired, save: PropTypes.func.isRequired };
