// Browser acceptance of both compiled clients with isolated, synthetic HTTP responses.
// Build with the example.test origins in clients/web/README.md. No external network.
const { chromium } = require('../clients/web/node_modules/playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ownerLocations = process.argv.includes('--owner-locations');
const output = path.resolve(__dirname, ownerLocations ? '../.local/dashboard-owner' : '../.local/dashboard');
fs.mkdirSync(output, { recursive: true });
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const studies = ['Cafetería de especialidad', 'Café de barrio', 'Café de altura'].map((businessIdea, i) => ({
  id: uuid(i), businessIdea, objective: 'Comparar precios', synthetic: true, state: 'Draft', createdAt: '2026-12-01T18:00:00Z',
}));
const scope = { synthetic: true, center: { latitude: -0.2202, longitude: -78.5123 }, maxRadiusM: 500, activityCode: 'cafeteria',
  revision: { studyVersion: 1, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const session = { access_token: 'synthetic-access', refresh_token: 'synthetic-refresh', expires_in: 3600,
  token_type: 'bearer', user: { id: uuid(9), user_metadata: { full_name: 'Rodney Andrade' } } };

async function run(browser, width, height, native) {
  const base = native ? 'https://localhost' : 'https://web.example.test';
  const folder = path.resolve(__dirname, native ? '../.local/native-client/dist' : '../clients/web/dist');
  const page = await browser.newPage({ viewport: { width, height }, reducedMotion: width === 320 ? 'reduce' : 'no-preference' });
  page.setDefaultTimeout(12000);
  const issues = [];
  page.on('pageerror', err => issues.push(err.message));
  const places = Array.from({ length: 12 }, (_, i) => ({ id: uuid(i + 20), name: 'Café ' + (i + 1),
    decision: i < 3 ? 'PENDING' : 'ACCEPTED', version: 1, attribution: 'Prueba local',
    position: { latitude: -.2202 + Math.cos(i * 2) * (.002 + .00075 * (i % 3)),
      longitude: -78.5123 + Math.sin(i * 2) * .0036 } }));
  const evidence = Array.from({ length: 33 }, (_, i) => ({ id: uuid(i + 50), version: 1,
    type: i < 28 ? 'PRICE' : 'SUPPLIER', review: i < 4 || (i >= 28 && i < 30) ? 'PENDING' : 'VERIFIED' }));
  let created;
  let searches = 0;
  const center = ownerLocations ? { latitude: -.183873, longitude: -78.484703 } : scope.center;
  const candidates = ['Andino', 'Grano', 'Nube', 'Alto', 'Aroma', 'Escuela'].map((name, index) => ({
    id: uuid(100 + index), name, category: index === 5 ? 'school' : 'cafeteria', decision: 'PENDING', version: 1,
    position: index < 2 ? { latitude: center.latitude + .0009 + index * .00001, longitude: center.longitude }
      : { latitude: center.latitude + Math.sin(index * 2) * .003,
      longitude: center.longitude + Math.cos(index * 2) * .003 },
  }));
  await page.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname: p } = new URL(req.url());
    if (origin === 'https://tile.openstreetmap.org' || origin === 'https://photon.komoot.io') {
      if (!ownerLocations) issues.push('Pilot contacted a map provider');
      if (req.headers().authorization) issues.push('Leaked authorization header');
      if (origin === 'https://tile.openstreetmap.org') {
        return route.fulfill({ contentType: 'image/svg+xml',
          body: '<svg xmlns="http://www.w3.org/2000/svg" width="256" height="256"><rect width="256" height="256" fill="#ebf3ff"/></svg>' });
      }
      return route.fulfill({ headers: { 'Access-Control-Allow-Origin': '*' }, json: { features: [
        { properties: { name: 'Parque La Carolina', city: 'Quito', countrycode: 'EC' },
          geometry: { type: 'Point', coordinates: [-78.484703, -0.183873] } },
      ] } });
    }
    if (origin === base && !p.startsWith('/api/')) {
      if (p !== '/' && !/^\/assets\/[\w.-]+$/.test(p)) return route.abort();
      return route.fulfill({ path: path.join(folder, p === '/' ? 'index.html' : p) });
    }
    const headers = { 'Access-Control-Allow-Origin': base, 'Access-Control-Allow-Headers': '*',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS' };
    const reply = json => route.fulfill({ json, headers });
    if (req.method() === 'OPTIONS') return reply({});
    if (origin === 'https://auth.example.test') return reply(p.endsWith('/token') ? session : {});
    if (origin !== (native ? 'https://gateway.example.test' : base) ||
        req.headers().authorization !== 'Bearer synthetic-access') {
      issues.push('Unexpected request ' + p);
      return route.abort();
    }
    if (p === '/api/v1/audit/access') return route.fulfill({ status: 404, headers, json: {} });
    if (p.endsWith('/account')) return reply({ accountId: uuid(9), roles: ['STUDY_OWNER'] });
    if (p.endsWith('/studies')) {
      if (req.method() === 'POST') {
        created = { ...studies[0], ...req.postDataJSON(), id: uuid(777), synthetic: !ownerLocations };
        return reply(created);
      }
      return reply({ studies: created ? [created, ...studies] : studies, hasMore: false });
    }
    if (p.endsWith('/scope')) return reply(created?.location ? { ...scope, synthetic: false,
      center: { latitude: created.location.latitude, longitude: created.location.longitude },
      maxRadiusM: created.location.radiusM, revision: { ...scope.revision, scopeReference: 'owner:quito' } } : scope);
    if (created && p.endsWith('/discoveries')) {
      searches++;
      if (req.headers()['x-study-scope'] !== created.geographicReference || !req.headers()['idempotency-key']) issues.push('Missing scope');
      const query = req.postDataJSON();
      if (query.radiusM !== (ownerLocations ? 750 : 500) || query.center.latitude !== center.latitude ||
          query.center.longitude !== center.longitude || query.activityCode !== 'cafeteria') issues.push('Incorrect geographic query');
      return reply({ studyId: created.id, outcome: 'SUCCEEDED', source: { provider: 'synthetic-local', synthetic: true,
        release: '2026-11-18.0', attribution: 'Prueba', license: 'Prueba' },
        matches: candidates.map((c, i) => ({ ...c, establishmentId: c.id, distanceM: 320 + i,
          kind: i === 5 ? 'CONTEXT' : 'COMPETITOR' })) });
    }
    if (p.endsWith('/establishments')) return reply({ items: created ? searches ? candidates.slice(0, 5) : [] : places });
    if (p.endsWith('/items')) return reply({ items: created ? [] : evidence });
    if (p.endsWith('/reviews')) {
      if (req.headers()['x-study-scope'] !== scope.revision.scopeReference || !req.headers()['idempotency-key']) issues.push('Missing fence');
      places[0].decision = req.postDataJSON().decision;
      return reply(places[0]);
    }
    if (p.includes('/items/')) return reply({ current: { version: 1, value: p.endsWith(uuid(78)) ? { supplier: { name: 'Proveedor de prueba', amount: 20, currency: 'USD' } } : { price: { product: 'Café', amount: null } } },
      provenance: { details: { attribution: 'Prueba' } } });
    return route.abort();
  });
  try {
    await page.goto(base);
    const button = name => page.getByRole('button', { name, exact: true });
    await page.getByLabel('Correo electrónico').fill('user@example.test');
    await page.getByLabel('Contraseña', { exact: true }).fill('synthetic-only');
    await button('Iniciar sesión').click();
    await button('Validar 3 locales').waitFor();
    await page.evaluate(() => Promise.all(Array.from(document.images, img => img.decode())));
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
    const guide = page.locator('.dash-guide > img');
    assert.equal(await guide.evaluate(img => getComputedStyle(img).animationName), 'none');
    assert.equal(await guide.evaluate(img => img.getAnimations().length), 0);
    // Capture the whole scrollable page with fixed navigation at the very end.
    if (width < 833) await page.setViewportSize({ width, height: await page.evaluate(() => document.documentElement.scrollHeight) });
    await page.screenshot({ path: path.join(output, 'panel-' + width + '.png'), fullPage: true });
    if (width < 833) await page.setViewportSize({ width, height });
    await button('Revisar 4 precios').click();
    await page.getByText(/Importe desconocido/).waitFor();
    await page.keyboard.press('Escape');
    await button('Revisar 2 cotizaciones').click();
    await page.getByText('Proveedor de prueba').waitFor();
    await button('Cerrar').click();
    await button('Validar 3 locales').click();
    await page.getByLabel('Motivo de la revisión').fill('Prueba de revisión');
    await button('Validar').click();
    await button('Validar 2 locales').waitFor();
    for (const label of ['Mapa', 'Informes', 'Continuar estudio', 'Ver todos']) {
      await button(label).click();
      await button('Cerrar').click();
    }
    await button('Nuevo estudio').click();
    await button('Cancelar').click();
    await button('Nuevo estudio').click();
    const tip = page.locator('.new-advice');
    const pose = async (name, title) => {
      await tip.getByRole('heading', { name: title }).waitFor();
      await tip.locator('img').evaluate(img => img.decode());
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
      return tip.locator('img').screenshot({ path: path.join(output, name + '-' + width + '.png') });
    };
    const poses = [];
    await page.getByLabel('Idea de negocio').fill('Cafetería de especialidad');
    poses.push(await pose('idea', 'Tu idea de negocio'));
    await page.getByLabel('Público propuesto').fill('Estudiantes y profesionales de la zona');
    poses.push(await pose('audience', '¿Para quién es?'));
    if (ownerLocations) {
      await button('Elegir ubicación').click();
      await button('Volver').click();
    } else {
      assert.equal(await button('Elegir ubicación').count(), 0);
      await button('Datos sintéticos de cafeterías').click();
    }
    assert.equal(await page.getByLabel('Idea de negocio').inputValue(), 'Cafetería de especialidad');
    poses.push(await pose('zone', ownerLocations ? 'Tu zona de estudio' : 'Una zona fija'));
    await page.mouse.move(0, 0);
    await page.getByLabel('Objetivo').fill('Comparar los precios y la oferta de las cafeterías cercanas.');
    poses.push(await pose('objective', 'Un buen objetivo'));
    assert.equal(new Set(poses.map(buffer => buffer.toString('base64'))).size, 4);
    await page.screenshot({ path: path.join(output, 'new-study-' + width + '.png'), fullPage: true });
    if (ownerLocations) {
      await button('Continuar').click();
      const marker = page.locator('.coffee-marker');
      await marker.waitFor();
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
      const start = await marker.boundingBox();
      await page.mouse.move(start.x + 20, start.y + 15);
      await page.mouse.down();
      await page.mouse.move(start.x + 45, start.y + 30, { steps: 8 });
      await page.mouse.up();
      await page.getByText('Punto seleccionado en Quito').waitFor();
      const search = page.getByLabel('Dirección o coordenadas');
      await search.fill('1, -78');
      await button('Buscar').click();
      assert.equal(await button('Confirmar ubicación').isDisabled(), true);
      await search.fill('La Carolina');
      await button('Buscar').click();
      await button('Parque La Carolina, Quito').click();
      const slider = page.getByRole('slider');
      await slider.press('End');
      assert.equal(await slider.inputValue(), '3000');
      await slider.press('Home');
      assert.equal(await slider.inputValue(), '100');
      await slider.fill('750');
      await page.getByText('750 m', { exact: true }).first().waitFor();
      await button('Centrar zona').click();
      await page.mouse.move(0, 0);
      await page.screenshot({ path: path.join(output, 'location-' + width + '.png'), fullPage: true });
      await button('Confirmar ubicación').click();
      await button('Cambiar ubicación').click();
      await page.getByRole('slider').fill('300');
      await page.keyboard.press('Escape');
    }
    await button('Crear estudio').click();
    await button('Análisis de competencia').waitFor();
    if (ownerLocations) {
      await button('Ampliar mapa').click();
      await page.locator('.coffee-marker').waitFor();
      await page.getByText(/Centro WGS84 · -0.183873, -78.484703/).waitFor();
      await button('Cerrar').click();
    } else {
      assert.equal(Object.hasOwn(created, 'location'), false);
      assert.equal(created.geographicReference, scope.revision.scopeReference);
    }
    await button('Análisis de competencia').click();
    assert.equal(searches, 0);
    await button('Buscar competidores').click();
    await button('Ver Andino').waitFor();
    await page.locator('.competitor-pin').first().waitFor();
    await page.getByText('Datos sintéticos · Solo para práctica').waitFor();
    await page.evaluate(() => Promise.all(Array.from(document.images, img => img.decode().catch(() => null))));
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
    assert.equal(await page.locator('.competitor-pin').count(), 5);
    for (const pin of await page.locator('.competitor-pin').all()) await pin.click({ trial: true });
    await page.mouse.move(0, 0);
    await page.screenshot({ path: path.join(output, 'competition-' + width + '.png'), fullPage: true });
    await button('Entorno').click();
    await button('Ver Escuela').waitFor();
    await button('Filtrar resultados').click();
    await page.getByLabel('Tipo de lugar').selectOption('school');
    assert.equal(await page.locator('.competition-row').count(), 1);
    await button('Competencia').click();
    await page.getByLabel('Filtrar por nombre').fill('nube');
    await button('Ver Nube').waitFor();
    assert.equal(await page.locator('.competition-row').count(), 1);
    assert.equal(searches, 1);
    await button('Volver al estudio').click();
    if (ownerLocations) {
      assert.deepEqual(created.location, { latitude: -0.183873, longitude: -78.484703, radiusM: 750 });
      assert.equal(created.geographicReference, 'owner:quito');
    }
    assert.equal(created.geographicVersion, 1);
    assert.equal(created.proposedAudience, 'Estudiantes y profesionales de la zona');
    await button('Cerrar sesión').click();
    await button('Iniciar sesión').waitFor();
    assert.equal(await page.getByRole('heading', { name: 'Mis estudios' }).count(), 0);
    assert.deepEqual(issues, []);
    console.log('PASS', native ? 'native' : 'web', width, height);
  } catch (error) {
    console.error(issues, (await page.locator('body').innerText()).slice(-450));
    throw error;
  } finally { await page.close(); }
}
(async () => {
  const browser = await chromium.launch();
  try {
    for (const size of [[1440, 1024, false], [390, 844, true], [1366, 820, true], [320, 720, false], [834, 1100, false]])
      await run(browser, ...size);
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
