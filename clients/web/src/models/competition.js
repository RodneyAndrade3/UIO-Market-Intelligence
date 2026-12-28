export const categories = {
  cafeteria: 'Cafetería', school: 'Centro educativo', university: 'Universidad',
  office: 'Oficina', shopping_mall: 'Centro comercial', transit_station: 'Estación',
};

// Display estimate for records without MS-03's distance. Never used to authorize a location.
function estimate(center, point) {
  if (!point) return null;
  const east = (point.longitude - center.longitude) * 111319.49 * Math.cos(center.latitude * Math.PI / 180);
  return Math.hypot(east, (point.latitude - center.latitude) * 110574.28);
}

export function competitionRows(scope, locations, discovery) {
  const matches = discovery?.matches || [];
  const distances = new Map(matches.map(m => [m.establishmentId, m.distanceM]));
  const places = new Map();
  for (const match of matches) {
    if (match.kind === 'CONTEXT' || !locations || locations.truncated) {
      places.set(match.establishmentId, { ...match, id: match.establishmentId });
    }
  }
  for (const item of locations?.items || []) {
    if (item.decision === 'REJECTED') {
      places.delete(item.id);
      continue;
    }
    const measured = distances.get(item.id);
    places.set(item.id, { ...item, kind: 'COMPETITOR',
      distanceM: measured ?? estimate(scope.center, item.position), estimated: measured == null });
  }
  return [...places.values()].sort((a, b) =>
    (a.distanceM ?? Infinity) - (b.distanceM ?? Infinity) || a.name.localeCompare(b.name, 'es'));
}

export function distanceText(item) {
  return item.distanceM == null ? 'Sin ubicación' : (item.estimated ? '≈ ' : '') + Math.round(item.distanceM) + ' m';
}

export function adviceFor(rows, context, discovery) {
  const [first, second] = rows.filter(row => row.position);
  if (context) {
    if (!first) return 'Busca centros educativos, oficinas y comercios para conocer mejor el entorno.';
    if (first.category === 'school' || first.category === 'university') {
      return 'Observa el flujo de personas a la entrada y salida de clases. Compara esos horarios con los de tu cafetería.';
    }
    return 'Observa cuántas personas pasan cerca de ' + first.name + ' por la mañana y a mediodía.';
  }
  if (!first) return discovery
    ? 'Verifica la zona a pie y agrega locales que falten. Una búsqueda vacía no descarta competencia.'
    : 'Busca cafeterías cercanas o agrega las que ya conoces. Confirma sus datos antes de tomar decisiones.';
  return 'Visita ' + first.name + (second ? ' y ' + second.name : '') + '. Compara sus precios y horarios antes de definir los tuyos.';
}

export function coverageMessage(discovery) {
  if (!discovery) return '';
  const { outcome, coverage, source } = discovery;
  if (outcome === 'FAILED') return 'Falló la consulta. Verifica los locales registrados o agrega uno manualmente.';
  if (outcome === 'PARTIAL') {
    const reason = {
      CANDIDATE_LIMIT: 'Se alcanzó el límite de resultados.',
      SNAPSHOT_BOUNDS: 'La fuente solo cubre parte del radio.',
      SNAPSHOT_UNAVAILABLE: 'No se pudo consultar la fuente externa.',
      MISSING_COORDINATES: 'Hay registros sin coordenadas.',
    }[coverage?.limitation];
    return 'Resultados parciales. ' + (reason || 'Verifica la cobertura en campo.');
  }
  if (source?.synthetic && outcome === 'SUCCEEDED') return 'Resultados de prueba dentro del radio autorizado.';
  if (source?.provider === 'study') return 'Solo se consultaron registros del estudio. Sin búsqueda externa.';
  if (outcome === 'EMPTY') return 'La consulta no encontró coincidencias en este radio.';
  return 'Verifica los resultados en campo. La cobertura puede ser incompleta.';
}
