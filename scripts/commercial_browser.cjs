// Synthetic HTTP only. Use the fixture builds described in clients/web/README.md.
const { chromium } = require('../clients/web/node_modules/playwright');
const assert = require('node:assert/strict');
const path = require('node:path');
const csp = require('../clients/desktop/src-tauri/tauri.conf.json').app.security.csp;
const uuid = n => '00000000-0000-4000-8000-' + String(n).padStart(12, '0');
const studies = ['Cafetería de especialidad'].map((businessIdea, i) => ({
  id: uuid(i), businessIdea, objective: 'Comparar precios', synthetic: true, state: 'Draft', createdAt: '2026-12-01T18:00:00Z',
}));
const scope = { synthetic: true, studyId: studies[0].id, center: { latitude: -0.2202, longitude: -78.5123 }, maxRadiusM: 500, activityCode: 'cafeteria',
  revision: { studyVersion: 1, controlEpoch: 1, scopeReference: 'synthetic:quito-pilot', scopeVersion: 1 } };
const session = { access_token: 'synthetic-access', refresh_token: 'synthetic-refresh', expires_in: 3600,
  token_type: 'bearer', user: { id: uuid(9), user_metadata: { full_name: 'Rodney Andrade' } } };

async function run(browser, width, height, native) {
  const base = native ? (width >= 1024 ? 'https://tauri.localhost' : 'https://localhost') : 'https://web.example.test';
  const folder = path.resolve(__dirname, native ? '../.local/native-client/dist' : '../clients/web/dist');
  const page = await browser.newPage({ viewport: { width, height }, reducedMotion: width === 320 ? 'reduce' : 'no-preference' });
  page.setDefaultTimeout(15000);
  const issues = [];
  page.on('pageerror', err => issues.push(err.message));
  const studyId = studies[0].id;
  const places = ['Café A', 'Café B'].map((name, i) => ({ name, id: uuid(20 + i), decision: 'ACCEPTED' }));
  const prices = places.map(({ id }, i) => ({ priceId: uuid(30 + i), productId: uuid(40), product: 'Latte',
    amount: i + 2, quantity: 250, unit: 'ml', presentation: 'Taza', currency: 'USD', revision: 1,
    establishmentId: id, observedOn: '2026-12-01', attribution: 'Ejemplo' }));
  const terms = { input: 'grano', kind: 'PUBLISHED_OFFER', coverage: 'Quito', currency: 'USD', unit: 'kg',
    minimumQuantity: 1, conditions: 'Contado', delivery: 'Retiro' };
  const suppliers = ['Molino A', 'Molino B'].map((name, i) => ({ supplierId: uuid(50 + i), name, location: 'Centro',
    quotes: [{ ...terms, name, location: 'Centro', evidenceId: uuid(60 + i), amount: 10 + i, verification: 'VERIFIED',
      expired: false, observedOn: '2026-12-01', validThrough: '2026-12-31' }] }));
  let offline = false;
  const ocr = new Set();
  await page.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname: p } = new URL(req.url());
    if (origin === base && (p === '/' || /^\/(assets|ocr)\/[\w.-]+$/.test(p))) {
      if (p.startsWith('/ocr/')) ocr.add(p);
      return route.fulfill({ path: path.join(folder, p === '/' ? 'index.html' : p),
        headers: native && (p === '/' || p.endsWith('worker.min.js')) ? { 'Content-Security-Policy': csp } : {} });
    }
    const headers = { 'Access-Control-Allow-Origin': base, 'Access-Control-Allow-Headers': '*',
      'Access-Control-Allow-Methods': 'GET, POST, PUT, OPTIONS' };
    const reply = json => route.fulfill({ json, headers });
    if (req.method() === 'OPTIONS') return reply({});
    if (origin === 'https://auth.example.test') return reply(p.endsWith('/token') ? session : {});
    if (origin === (native ? 'https://gateway.example.test' : base) && req.headers().authorization === 'Bearer synthetic-access') {
      if (p === '/api/v1/audit/access') return route.fulfill({ status: 404, headers, json: {} });
      if (p.endsWith('/account')) return reply({ accountId: uuid(9), roles: ['STUDY_OWNER'] });
      if (p.endsWith('/studies')) return reply({ studies, hasMore: false });
      if (p.endsWith('/scope')) return reply(scope);
      if (p.endsWith('/establishments')) return reply({ items: places });
      if (p.endsWith('/items')) return reply({ items: [] });
      if (offline) return route.fulfill({ status: 503, headers });
      if (p.endsWith('/prices')) return reply({ studyId, page: 0, total: 2, items: prices });
      if (p.endsWith('/compare')) return reply({ studyId, page: 0, total: 2, n: 2, productId: uuid(40), currency: 'USD',
        unit: 'ml', mean: 0.01, median: 0.01, min: 0.008, max: 0.012,
        items: prices.map(row => ({ priceId: row.priceId, revision: 1, normalizedAmount: row.amount / 250 })) });
      if (p.endsWith('/suppliers')) return reply({ studyId, total: 2, offset: 0, suppliers,
        comparisons: [{ terms, count: 2, average: 10.5 }] });
    }
    issues.push('Unexpected request ' + p);
    return route.abort();
  });
  try {
    await page.goto(base);
    const button = name => page.getByRole('button', { name, exact: true });
    await page.getByLabel('Correo electrónico').fill('user@example.test');
    await page.getByLabel('Contraseña', { exact: true }).fill('synthetic-only');
    await button('Iniciar sesión').click();
    await button('Análisis de competencia').click();
    await button('Filtrar resultados').click();
    await page.getByLabel('Filtrar por nombre').fill('Café A');
    await button('Comparar precios').click();
    await page.getByText('Mediana $2.50').waitFor();
    assert.equal(await button('Buscar menú').count(), 0);
    await button('Escanear menú').click();
    await checkOcr(page);
    assert.ok(ocr.has(native ? '/ocr/spa.traineddata' : '/ocr/spa.traineddata.gz'));
    assert.ok(await page.getByRole('dialog').evaluate(el => el.scrollWidth <= el.clientWidth + 1));
    await button('Cerrar registro').click();
    await button('Seguir editando').click();
    assert.equal(await page.getByLabel('Precio (USD)').inputValue(), '3.50');
    await button('Cerrar registro').click();
    await button('Descartar cambios').click();
    await button('Registrar precio').click();
    await page.getByRole('dialog').getByLabel('Producto', { exact: true }).fill('Café de prueba');
    await page.getByRole('dialog').getByLabel('Fuente o referencia').fill('Fuente A');
    const missing = page.getByLabel('Motivo si falta el precio');
    await missing.fill('Falta confirmar');
    await page.getByLabel('Precio (USD)').fill('2,50');
    await page.getByLabel('Precio (USD)').fill('');
    assert.equal(await missing.inputValue(), 'Falta confirmar');
    await page.getByRole('combobox', { name: 'Local verificado' }).selectOption({ index: 1 });
    await button('Seguir editando').click();
    assert.equal(await page.getByRole('dialog').getByLabel('Fuente o referencia').inputValue(), 'Fuente A');
    assert.equal(await page.getByRole('combobox', { name: 'Local verificado' }).inputValue(), places[0].id);
    await page.keyboard.press('Escape');
    await button('Descartar cambios').click();
    await button('Volver a competencia').click();
    assert.equal(await page.getByLabel('Filtrar por nombre').inputValue(), 'Café A');
    await button('Volver al estudio').click();
    await button('Proveedores y cotizaciones').click();
    await page.getByRole('heading', { name: 'Promedios por condiciones' }).waitFor();
    assert.doesNotMatch(await page.locator('.offers').innerText(), /Molino/);
    await button('Calcular costo con Molino A · grano').click();
    await page.getByLabel('Consumo por porción (kg)').fill('0,025');
    await page.getByLabel('Producto de venta').selectOption({ index: 1 });
    await page.getByText(/10.0%/).waitFor();
    await button('Registrar oferta').click();
    const dialog = page.getByRole('dialog');
    assert.ok(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth + 1));
    assert.ok(await button('Confirmar y publicar').isDisabled());
    await dialog.getByLabel('Motivo del precio pendiente').fill('Sin dato');
    await dialog.getByLabel('Precio por unidad (USD)').fill('10');
    assert.equal(await dialog.getByLabel('Confirmación opcional').inputValue(), '');
    await dialog.getByLabel('Precio por unidad (USD)').fill('');
    assert.equal(await dialog.getByLabel('Motivo del precio pendiente').inputValue(), 'Sin dato');
    await button('Cerrar registro').click();
    await button('Descartar cambios').click();
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width);
    offline = true;
    await button('Actualizar').click();
    await page.getByRole('alert').waitFor();
    assert.equal(await page.locator('.offers').count(), 0);
    await button('Volver al estudio').click();
    await button('Comparar precios').click();
    await page.getByRole('alert').waitFor();
    assert.ok(await button('Registrar precio').isDisabled());
    await button('Cerrar sesión').click();
    await button('Iniciar sesión').waitFor();
    assert.deepEqual(issues, []);
    console.log('PASS commercial client', native ? 'native with Windows CSP' : 'web', width);
  } catch (error) {
    console.error(issues, (await page.locator('body').innerText()).slice(-500));
    throw error;
  } finally { await page.close(); }
}

async function checkOcr(page) {
  const field = name => page.getByRole('dialog').getByLabel(name, { exact: true });
  const buffer = await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = 980;
    canvas.height = 170;
    const ctx = canvas.getContext('2d');
    ctx.fillStyle = 'white';
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = 'black';
    ctx.font = '62px Arial';
    ctx.fillText('Latte 250 ml     $3.50', 52, 105);
    return canvas.toDataURL().split(',')[1];
  });
  await field('Elegir imagen').setInputFiles({ name: 'menu.png', mimeType: 'image/png', buffer: Buffer.from(buffer, 'base64') });
  await field('Producto').waitFor({ timeout: 30000 });
  assert.match(await field('Producto').inputValue(), /latte/i);
  assert.equal(await field('Precio (USD)').inputValue(), '3.50');
}

(async () => {
  const browser = await chromium.launch();
  try {
    for (const size of [[320, 720, false], [390, 844, true], [1366, 820, true]]) await run(browser, ...size);
  } finally { await browser.close(); }
})().catch(error => { console.error(error); process.exitCode = 1; });
