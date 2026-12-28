// Translate only exact MS-08 templates. Preserve owner text and unfamiliar server wording.
const messages = new Map([
  ['Accepted observations conflict. Verify them against the original sources.', 'Hay datos aceptados que se contradicen. Comprueba las fuentes originales.'],
  ['No accepted observations for this topic.', 'Todavía no hay observaciones aceptadas sobre este tema.'],
  ['No pair of known prices from distinct establishments in one comparison group.', 'Faltan precios conocidos de dos locales distintos en un mismo grupo comparable.'],
  ['Nearby places cannot establish who lives here or who would buy.', 'La cercanía de los locales no permite saber quién vive aquí ni quién compraría.'],
  ['The set of competitors may be incomplete.', 'La lista de competidores puede estar incompleta.'],
  ['It is unclear which offers can be compared.', 'No está claro qué ofertas se pueden comparar.'],
  ['A local price comparison would be unreliable.', 'La comparación de precios locales sería poco fiable.'],
  ['Supply feasibility is uncertain.', 'No se puede confirmar la viabilidad del abastecimiento.'],
  ['Permitted directories and field visits', 'Directorios autorizados y visitas de campo'],
  ['Dated menus and product catalogues', 'Menús y catálogos de productos con fecha'],
  ['Dated price lists from distinct establishments', 'Listas de precios con fecha de distintos establecimientos'],
  ['Propose a survey on purchase frequency and preferences. Confirm audiences before recruitment.', 'Propón una encuesta de frecuencia de compra y preferencias. Confirma el público antes de convocarlo.'],
  ['Record products with their presentation, quantity and unit.', 'Registra los productos con su presentación, cantidad y unidad.'],
  ['Collect comparable amounts with units, currency, taxes and promotion status.', 'Reúne precios comparables con unidades, moneda, impuestos y condiciones de promoción.'],
  ['Request quotes with validity, minimum order and delivery terms.', 'Pide cotizaciones con vigencia, pedido mínimo y condiciones de entrega.'],
  ['Local residents', 'Residentes de la zona'], ['Local workers', 'Personas que trabajan en la zona'],
  ['Coffee shop consumers', 'Clientes de cafeterías'],
]);

export function gapText(value, area) {
  if (value === 'Geographic coverage is SYNTHETIC in ' + area + '.') return 'La cobertura geográfica es sintética en ' + area + '.';
  if (value === 'Consenting participants in ' + area) return 'Participantes que den su consentimiento en ' + area;
  if (value === 'Suppliers serving ' + area) return 'Proveedores que atienden en ' + area;
  if (value === 'Verify competing cafeteria establishments in ' + area + '.') return 'Verifica las cafeterías competidoras en ' + area + '.';
  return messages.get(value) ?? value;
}
