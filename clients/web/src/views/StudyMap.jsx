import PropTypes from 'prop-types';

const paths = {
  filter: 'M3 5h8m4 0h6M3 12h3m4 0h11M3 19h11m4 0h3M15 5a2 2 0 1 1-4 0 2 2 0 1 1 4 0M10 12a2 2 0 1 1-4 0 2 2 0 1 1 4 0M18 19a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  audience: 'M14 20v-2a6 5 0 0 0-12 0v2M12 7a4 4 0 1 1-8 0 4 4 0 0 1 8 0M16 3a4 4 0 0 1 0 8m1 3q5 0 5 5v1',
  info: 'M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0M12 11v6m0-10v.5',
  home: 'M2 11 12 2l10 9M5 9v12h5v-7h4v7h5V9',
  studies: 'm2 7 10-5 10 5-10 5z M2 12l10 5 10-5M2 17l10 5 10-5',
  pin: 'M20 10c0 5-8 12-8 12S4 15 4 10a8 8 0 1 1 16 0ZM15 10a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
  chart: 'M2 21h20M5 17v-6m6 6V4m6 13V8',
  arrow: 'M4 12h16m-7-7 7 7-7 7',
  plus: 'M4 12h16M12 4v16',
  close: 'M5 5l14 14M5 19 19 5',
  expand: 'M14 4h6v6m0-6-6 6M4 14v6h6m-6 0 6-6',
  bell: 'M3 18h18l-2-4V9a7 7 0 0 0-14 0v5ZM10 21q2 2 4 0',
  person: 'M16 7a4 4 0 1 1-8 0 4 4 0 1 1 8 0M4 21v-2a8 6 0 0 1 16 0v2',
  exit: 'M10 3H4v18h6m-1-9h13m-5-5 5 5-5 5',
  sun: 'M18 12a6 6 0 1 1-12 0 6 6 0 1 1 12 0M12 1v2m0 18v2M1 12h2m18 0h2M4 4l2 2m12 12 2 2M4 20l2-2M18 6l2-2',
  store: 'M4 12v9h16v-9M4 3h16l2 6q-2 5-5 1-2 4-5 0-3 4-5 0-3 4-5-1zM8 3 7 10m5-7v7m4-7 1 7M9 21v-6h6v6',
  tag: 'M3 3h9l10 10-9 9L3 12ZM9 8a1 1 0 1 1-2 0 1 1 0 1 1 2 0',
  truck: 'M4 18H2V5h13v13H8m7-10h4l3 5v5h-2m-5 0h1M8 18a2 2 0 1 1-4 0 2 2 0 1 1 4 0m12 0a2 2 0 1 1-4 0 2 2 0 1 1 4 0',
  coffee: 'M3 9h14v3a7 7 0 0 1-14 0zm14 1h2a3 3 0 0 1 0 6h-3M2 21h17M6 6q-2-2 0-4m4 4q-2-2 0-4m4 4q-2-2 0-4',
};

export function Icon({ name }) {
  return <svg viewBox="0 0 24 24" aria-hidden="true" fill="none" stroke="currentColor" strokeLinecap="round"
    strokeLinejoin="round" strokeWidth="1.8"><path d={paths[name]} /></svg>;
}
Icon.propTypes = { name: PropTypes.string.isRequired };

// Local east/north approximation for display only. Scope authorization and distances belong to MS-03.
export function StudyMap({ info, loading }) {
  const { scope, places } = info;
  if (!scope) return <span>{loading ? 'Cargando mapa…' : 'Zona no disponible'}</span>;
  const { center, maxRadiusM } = scope;
  const scale = 88 / maxRadiusM;
  return <div className="study-map">
    <svg role="img" aria-label={'Mapa de competidores en un radio de ' + maxRadiusM + ' metros'} viewBox="-150 -110 300 220">
      <circle r="88" fill="#6299ff" fillOpacity=".18" stroke="#316ada" strokeWidth="1.5" strokeDasharray="5 4" />
      <circle r="44" stroke="#83aeed" fill="none" strokeDasharray="2 3" />
      <path d="M0-88V88M-88 0H88" stroke="#83aeed" strokeDasharray="2 3" />
      <path fill="#ffc520" d="M0 0Q-17-16-17-25a17 17 0 1 1 34 0Q17-16 0 0" />
      <path d={paths.coffee} transform="translate(-12 -38)" stroke="#041338" fill="none" strokeWidth="2" />
      {places?.filter(p => p.position).map(({ id, position, name }) => {
        const x = (position.longitude - center.longitude) * 111319 * Math.cos(center.latitude * Math.PI / 180);
        const y = (center.latitude - position.latitude) * 110574;
        return <g key={id} transform={'translate(' + x * scale + ' ' + y * scale + ')'}>
          <title>{name}</title>
          <path d="M0 0Q-6-6-6-10a6 6 0 1 1 12 0Q6-6 0 0" fill="#041338" stroke="white"/>
          <circle cy="-10" r="2" fill="white" />
        </g>;
      })}
    </svg>
    <small>N ↑</small>
    <small>Quito · {maxRadiusM} m</small>
  </div>;
}
StudyMap.propTypes = { info: PropTypes.object.isRequired, loading: PropTypes.bool };
