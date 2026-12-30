import { expect, it } from 'vitest';
import { adviceFor, competitionRows, coverageMessage, distanceText } from './competition.js';

const scope = { center: { latitude: -0.184, longitude: -78.485 } };
const first = { id: 'one', name: 'Local A', position: scope.center };
const second = { id: 'two', name: 'Local B', position: { ...scope.center, latitude: -0.185 } };
const discovery = { matches: [
  { establishmentId: 'one', kind: 'COMPETITOR', distanceM: 4 },
  { establishmentId: 'three', kind: 'CONTEXT', distanceM: 68, category: 'school', position: scope.center },
] };

it('merges by id, preserves authoritative distances and distinguishes context from competitors', () => {
  const rows = competitionRows(scope, { items: [second, first] }, discovery);
  expect(rows.map(r => r.id)).toEqual(['one', 'three', 'two']);
  expect(distanceText(rows[0])).toBe('4 m');
  expect(distanceText(rows[2])).toBe('≈ 111 m');
  expect(adviceFor([rows[1]], true)).toContain('clases');
  expect(adviceFor([rows[0], rows[2]], false)).toContain('Local A y Local B');
});

it('removes rejected records even when the feed is partial and keeps unlocated records last', () => {
  const feed = { items: [{ id: 'x', name: 'Unknown' }, { ...first, decision: 'REJECTED' }], truncated: true };
  const rows = competitionRows(scope, feed, discovery);
  expect(rows.map(row => row.id)).toEqual(['three', 'x']);
  expect(distanceText(rows[1])).toBe('Sin ubicación');
});

it('distinguishes partial coverage, an unavailable source and manual-only discovery', () => {
  expect(coverageMessage({ outcome: 'PARTIAL', coverage: { limitation: 'CANDIDATE_LIMIT' } })).toContain('límite');
  expect(coverageMessage({ outcome: 'FAILED' })).toContain('Falló');
  expect(coverageMessage({ outcome: 'EMPTY', source: { provider: 'study' } })).toContain('Sin búsqueda externa');
  expect(adviceFor([], false, discovery)).toContain('no descarta competencia');
});
