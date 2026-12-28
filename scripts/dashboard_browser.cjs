// Browser acceptance of both compiled clients with isolated, synthetic HTTP responses.
// Build with the example.test origins in clients/web/README.md. No external network.
const { chromium } = require('../clients/web/node_modules/playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const output = path.resolve(__dirname, '../.local/dashboard');
fs.mkdirSync(output, { recursive: true });
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const studies = ['Cafetería de especialidad', 'Café de barrio', 'Café de altura'].map((businessIdea, i) => ({
  id: uuid(i), businessIdea, objective: 'Comparar precios', synthetic: true, state: 'Draft', createdAt: '2026-12-01T18:00:00Z',
}));
const scope = { center: { latitude: -0.2202, longitude: -78.5123 }, maxRadiusM: 500, activityCode: 'cafeteria',
  revision: { studyVersion: 1, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const session = { access_token: 'synthetic-access', refresh_token: 'synthetic-refresh', expires_in: 3600,
  token_type: 'bearer', user: { id: uuid(9), user_metadata: { full_name: 'Rodney Andrade' } } };

async function run(browser, width, height, native) {
  const base = native ? 'https://localhost' : 'https://web.example.test';
  const folder = path.resolve(__dirname, native ? '../.local/native-client/dist' : '../clients/web/dist');
  const page = await browser.newPage({ viewport: { width, height }, reducedMotion: width === 320 ? 'reduce' : 'no-preference' });
  page.setDefaultTimeout(6000);
  const issues = [];
  page.on('pageerror', err => issues.push(err.message));
  const places = Array.from({ length: 12 }, (_, i) => ({ id: uuid(i + 20), name: 'Café ' + (i + 1),
    decision: i < 3 ? 'PENDING' : 'ACCEPTED', version: 1, attribution: 'Prueba local',
    position: { latitude: -.2202 + Math.cos(i * 2) * (.002 + .00075 * (i % 3)),
      longitude: -78.5123 + Math.sin(i * 2) * .0036 } }));
  const evidence = Array.from({ length: 33 }, (_, i) => ({ id: uuid(i + 50), version: 1,
    type: i < 28 ? 'PRICE' : 'SUPPLIER', review: i < 4 || (i >= 28 && i < 30) ? 'PENDING' : 'VERIFIED' }));
  let created;
  await page.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname: p } = new URL(req.url());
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
    if (p.endsWith('/account')) return reply({ accountId: uuid(9), roles: ['STUDY_OWNER'] });
    if (p.endsWith('/studies')) {
      if (req.method() === 'POST') {
        created = { ...studies[0], ...req.postDataJSON(), id: uuid(777) };
        return reply(created);
      }
      return reply({ studies: created ? [created, ...studies] : studies, hasMore: false });
    }
    if (p.endsWith('/scope')) return reply(scope);
    if (p.endsWith('/establishments')) return reply({ items: created ? [] : places });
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
    await button('Datos sintéticos de cafeterías').click();
    poses.push(await pose('zone', 'Una zona fija'));
    await page.mouse.move(0, 0);
    await page.getByLabel('Objetivo').fill('Comparar los precios y la oferta de las cafeterías cercanas.');
    poses.push(await pose('objective', 'Un buen objetivo'));
    assert.equal(new Set(poses.map(buffer => buffer.toString('base64'))).size, 4);
    await page.screenshot({ path: path.join(output, 'new-study-' + width + '.png'), fullPage: true });
    await button('Crear estudio').click();
    await button('Buscar competidores').waitFor();
    assert.equal(created.geographicReference, scope.revision.scopeReference);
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
