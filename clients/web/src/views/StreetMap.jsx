import { useEffect, useEffectEvent, useRef, useState } from 'react';
import PropTypes from 'prop-types';
import L from 'leaflet';
import 'leaflet/dist/leaflet.css';
import { quito, inQuito } from '../models/location.js';
import './street-map.css';

const bounds = [[quito.south, quito.west], [quito.north, quito.east]];
const icon = L.divIcon({ className: 'coffee-marker', iconSize: [42, 48], iconAnchor: [21, 48],
  html: '<svg viewBox="0 0 42 48" aria-hidden="true"><path fill="#ffc520" d="M21 48C17 42 1 31 1 20a20 20 0 0 1 40 0c0 11-16 22-20 28"/><path stroke="#041338" stroke-width="2" stroke-linecap="round" fill="none" d="M11 17h16v3a8 8 0 0 1-16 0zM27 18h2a3 3 0 0 1 0 6h-3M10 30h20M15 14c2-2-2-3 0-5m4 5c2-2-2-3 0-5m4 5c2-2-2-3 0-5"/></svg>' });

export default function StreetMap({ point, radius, onPick, places, onSelect, streets = true }) {
  const container = useRef(null);
  const layers = useRef(null);
  const [offline, setOffline] = useState(false);
  const [outside, setOutside] = useState(false);
  const editable = Boolean(onPick);
  const { latitude, longitude } = point;
  const select = useEffectEvent(place => onSelect?.(place));
  const pick = useEffectEvent(({ lat, lng }) => {
    const next = { latitude: +lat.toFixed(6), longitude: +lng.toFixed(6) };
    setOutside(!inQuito(next));
    if (inQuito(next)) onPick(next);
    else layers.current.marker.setLatLng([latitude, longitude]);
  });

  useEffect(() => {
    const node = container.current;
    const map = L.map(node, { maxBounds: bounds, maxBoundsViscosity: 1, minZoom: 10, maxZoom: 19,
      zoomControl: false, zoomSnap: 0.25, fadeAnimation: false, attributionControl: false });
    L.control.zoom({ position: 'topright', zoomInTitle: 'Acercar', zoomOutTitle: 'Alejar' }).addTo(map);
    if (streets) L.control.attribution({ prefix: false }).addTo(map);
    if (streets) L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
      referrerPolicy: 'origin', maxZoom: 19, keepBuffer: 1,
      attribution: '© <a target="_blank" rel="noopener noreferrer" href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>',
    }).on('tileerror', () => setOffline(true)).on('tileload', () => setOffline(false)).addTo(map);
    const marker = L.marker([0, 0], { icon, draggable: editable, interactive: editable, keyboard: false, title: 'Centro del estudio' });
    if (editable) {
      map.on('click', event => pick(event.latlng));
      marker.on('dragend', () => pick(marker.getLatLng()));
    }
    const circle = L.circle([0, 0], { interactive: false, weight: 2.5, color: '#1c5adb', fillOpacity: .18, dashArray: '7 5' });
    const records = L.layerGroup().addTo(map);
    layers.current = { map, marker, circle, records };
    const observer = new ResizeObserver(() => {
      map.invalidateSize({ pan: false });
      map.fitBounds(circle.getBounds(), { padding: [25, 25], animate: false });
    });
    observer.observe(node);
    return () => { observer.disconnect(); map.remove(); };
  }, [editable, streets]);

  useEffect(() => {
    const { map, marker, circle, records } = layers.current;
    const center = L.latLng(latitude, longitude);
    // A Leaflet circle only knows its projected bounds after its first render.
    const fit = () => map.fitBounds(center.toBounds(radius * 2), { padding: [25, 25], animate: false });
    // Update the ring immediately. Wait for the slider to settle before fetching another zoom level.
    if (!map.hasLayer(circle) || !circle.getLatLng().equals(center)) fit();
    const resize = setTimeout(fit, 220);
    circle.setLatLng(center).setRadius(radius);
    if (!map.hasLayer(circle)) circle.addTo(map);
    marker.setLatLng(center).addTo(map);
    records.clearLayers();
    if (editable) {
      const end = L.latLng(latitude, center.toBounds(radius * 2).getEast());
      L.polyline([center, end], { interactive: false, color: '#17468d', weight: 2 }).addTo(records);
      L.tooltip({ permanent: true, direction: 'top', offset: [0, -3], className: 'radius-label' })
        .setLatLng([latitude, (longitude + end.lng) / 2]).setContent(radius + ' m').addTo(records);
    }
    return () => clearTimeout(resize);
  }, [latitude, longitude, radius, editable, streets]);

  useEffect(() => {
    if (editable) return;
    const { map, marker, records } = layers.current;
    const pins = [];
    records.clearLayers();
    for (const [index, place] of (places || []).entries()) {
      if (!place.position) continue;
      const name = document.createElement('span');
      name.textContent = place.name;
      const position = [place.position.latitude, place.position.longitude];
      if (onSelect) {
        const pin = L.marker(position, {
          icon: L.divIcon({ className: 'competitor-pin', html: String(index + 1),
            iconSize: [29, 29], iconAnchor: [14, 33] }),
          riseOnHover: true, title: place.name,
        }).addTo(records).bindTooltip(name);
        pins.push(pin);
        pin.getElement().setAttribute('aria-label', 'Mapa · ' + (index + 1) + ' · ' + place.name);
        pin.on('click', () => select(place));
        pin.on('keydown', event => {
          if (['Enter', ' '].includes(event.originalEvent.key)) {
            event.originalEvent.preventDefault();
            select(place);
          }
        });
      } else L.circleMarker(position, {
        radius: 6, weight: 2, color: 'white', fillColor: '#041338', fillOpacity: 1,
      }).bindTooltip(name).addTo(records);
    }
    // Keep nearby buttons clear of each other and the center marker.
    // Draw a line back to the original WGS84 location for any displaced pin.
    const guides = L.layerGroup().addTo(records);
    function separatePins() {
      guides.clearLayers();
      const origin = map.latLngToLayerPoint(marker.getLatLng());
      const placed = [{ x: origin.x, y: origin.y - 6, gap: 39 }];
      for (const pin of pins) {
        const target = map.latLngToLayerPoint(pin.getLatLng());
        let x = target.x;
        for (let i = 1; placed.some(p => Math.abs(p.y - target.y) < p.gap && Math.abs(p.x - x) < p.gap); i++) {
          x = target.x + (i % 2 ? -1 : 1) * Math.ceil(i / 2) * 40;
        }
        placed.push({ x, y: target.y, gap: 34 });
        if (x !== target.x) {
          L.polyline([pin.getLatLng(), map.layerPointToLatLng([x, target.y])],
            { interactive: false, weight: 1.5, color: '#163c75' }).addTo(guides);
        }
        pin.getElement().style.marginLeft = (x - target.x - 14) + 'px';
      }
    }
    separatePins();
    map.on('zoomend', separatePins);
    return () => map.off('zoomend', separatePins);
  }, [places, editable, onSelect, streets]);

  return <div className="street-map">
    <div className={streets ? "street-canvas" : "street-canvas pilot-grid"} ref={container} role="region" aria-label="Mapa de la zona de estudio" />
    <button type="button" className="recenter" aria-label="Centrar zona" onClick={() => {
      const { map, circle } = layers.current;
      map.fitBounds(circle.getBounds(), { padding: [25, 25], animate: false });
      setOutside(false);
    }}>⌖</button>
    {(offline || outside) && <span role="status">{outside ? 'Elige un punto dentro de la zona de Quito.'
      : 'Mapa sin conexión. Verifica las coordenadas.'}</span>}
  </div>;
}
StreetMap.propTypes = { point: PropTypes.object.isRequired, radius: PropTypes.number.isRequired,
  streets: PropTypes.bool, onPick: PropTypes.func, onSelect: PropTypes.func, places: PropTypes.array };
