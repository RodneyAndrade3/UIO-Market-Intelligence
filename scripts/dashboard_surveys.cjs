// --synthetic uses in-memory HTTP responses. The service runner supplies local ports instead.
// Both paths use the same owner and public browser assertions. Never print the survey capability.
const assert = require('node:assert/strict');
const path = require('node:path');

async function reply(route, fixture, port, headers = {}, intercept) {
  const req = route.request();
  if (fixture) {
    let result;
    try { result = fixture(req); }
    catch { return route.fulfill({ status: 500, headers, json: {} }); }
    if (intercept?.(result.json, result.status === 200)) return route.abort('failed');
    return route.fulfill({ ...result, headers });
  }
  const { pathname, search } = new URL(req.url());
  const response = await route.fetch({ url: 'http://127.0.0.1:' + port + pathname + search, maxRedirects: 0 });
  if (intercept && intercept(await response.json(), response.ok())) return route.abort('failed');
  return route.fulfill({ response, headers: { ...response.headers(), ...headers } });
}

module.exports = async function checkSurveys(page, button, fixture) {
  const port = process.env.ACCOUNTS_PORT;
  if (!fixture) assert.match(port, /^\d+$/);
  const title = 'Preferencias del barrio';
  const field = name => page.getByLabel(name, { exact: true });
  await button('Encuestas').click();
  await page.getByRole('alert').filter({ hasText: /no están disponibles/ }).waitFor();
  assert.ok(await button('Nueva encuesta').isDisabled());
  await button('Actualizar encuestas').click();
  await button('Nueva encuesta').click();
  await field('Título de la encuesta').fill('Borrador');
  await field('Público objetivo').fill('Visitantes de cafeterías de Quito');
  await field('Método de convocatoria').fill('Enlace compartido en el local');
  await button('Añadir pregunta').click();
  await field('Pregunta').fill('¿Qué bebida prefieres?');
  await field('Objetivo de la pregunta').fill('Conocer la bebida preferida');
  await field('Justificación').fill('Falta estimar preferencias para el menú');
  await page.getByRole('combobox', { name: 'Tipo de respuesta', exact: true }).selectOption('SINGLE_CHOICE');
  await field('Opciones (una por línea)').fill('Café\nTé');
  await button('Guardar borrador').click();
  await button('Editar').click();
  await field('Título de la encuesta').fill(title);
  await button('Guardar borrador').click();
  await page.getByText('Borrador · Versión 2', { exact: true }).waitFor();
  assert.ok(await button('Aprobar versión').isDisabled());
  await page.getByLabel(/Confirmo el público/).check();
  await button('Aprobar versión').click();
  await field('Cierre (hora local)').fill('2035-11-02T14:30');
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  // Capture the publication step too, before we know which capability to check.
  const ownerTraffic = [];
  page.on('console', message => ownerTraffic.push(message.text()));
  page.on('request', req => ownerTraffic.push(req.url(), JSON.stringify(req.headers()), req.postData() || ''));
  await page.evaluate(() => {
    // Keep this test out of the system clipboard.
    Object.defineProperty(navigator, 'clipboard', { value: {
      async writeText(text) { window.copiedLink = text; },
    } });
  });
  await button('Publicar encuesta').click();
  const link = await field('Enlace para compartir').inputValue();
  assert.ok(/^https:\/\/web\.example\.test\/#\/survey\/[\w-]{43}$/.test(link));
  await button('Copiar enlace').click();
  await button('Enlace copiado').waitFor();
  assert.ok(await page.evaluate(expected => {
    const copied = window.copiedLink;
    delete window.copiedLink;
    return copied === expected;
  }, link));
  const browser = page.context().browser();
  const tab = await browser.newPage({ viewport: { width: 390, height: 844 }, serviceWorkers: 'block' });
  tab.setDefaultTimeout(16000);
  // A same-origin fetch would attach this cookie without credentials: 'omit'.
  await tab.context().addCookies([{ name: 'synthetic_account', value: 'private',
    domain: 'web.example.test', path: '/api/', secure: true, httpOnly: true }]);
  let responseId;
  let attempts = 0;
  let originalBody;
  const errors = [];
  const secret = new URL(link).hash.slice('#/survey/'.length);
  const checkLogs = message => {
    if (message.text().includes(secret)) errors.push('capability in console');
  };
  tab.on('console', checkLogs);
  const ownerStorageClean = () => page.evaluate(token =>
    !JSON.stringify([localStorage, sessionStorage]).includes(token), secret);
  await tab.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname } = new URL(req.url());
    const headers = await req.allHeaders();
    if (req.url().includes(secret) || JSON.stringify(headers).includes(secret) ||
        origin !== 'https://web.example.test' || headers.authorization || headers.cookie || headers.referer) {
      errors.push('unexpected credentials or origin');
      return route.abort();
    }
    if (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname)) {
      return route.fulfill({ path: path.join(__dirname, '../clients/web/dist', pathname === '/' ? 'index.html' : pathname) });
    }
    if (req.method() !== 'POST' || !/^\/api\/v1\/public\/surveys\/(form|responses)$/.test(pathname)) {
      errors.push('unexpected endpoint');
      return route.abort();
    }
    let payload;
    try { payload = req.postDataJSON(); }
    catch {
      errors.push('non-JSON participant request');
      return route.abort();
    }
    if (payload?.token !== secret || (pathname.endsWith('/responses') && payload.submission?.accepted !== true)) {
      errors.push('invalid participation body');
      return route.abort();
    }
    if (!pathname.endsWith('/responses')) return reply(route, fixture, port);
    attempts++;
    if (!originalBody) originalBody = req.postData();
    else if (originalBody !== req.postData()) errors.push('retry changed request ID or answers');
    return reply(route, fixture, port, {}, (receipt, ok) => {
      if (attempts === 1 && ok) {
        responseId = receipt.id;
        return true; // The server committed, but the reply was lost.
      }
      if (responseId !== receipt.id) errors.push('retry returned another receipt');
      return false;
    });
  });
  try {
    assert.ok(await ownerStorageClean());
    await tab.goto(link);
    await tab.getByRole('heading', { name: title }).waitFor();
    assert.equal(new URL(tab.url()).hash.length, 0);
    assert.ok(await tab.evaluate(() => !localStorage.length && !sessionStorage.length));
    assert.equal(await tab.getByText('Falta estimar preferencias para el menú').count(), 0);
    assert.ok(await tab.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
    await tab.getByLabel('Café', { exact: true }).check();
    await tab.getByRole('button', { name: 'Enviar respuestas' }).click();
    assert.equal(attempts, 0);
    await tab.getByLabel(/He leído el aviso/).check();
    await tab.getByRole('button', { name: 'Enviar respuestas' }).click();
    await tab.getByRole('button', { name: 'Reintentar envío' }).waitFor();
    assert.ok(await tab.getByLabel('Té', { exact: true }).isDisabled());
    await tab.getByRole('button', { name: 'Reintentar envío' }).click();
    await tab.getByText('Gracias por participar').waitFor();
    assert.equal(attempts, 2);
    assert.ok(responseId);
    await tab.getByText(responseId).waitFor();
    await button('Resultados').click();
    await page.getByText('Recibidas 1 · Excluidas 0').waitFor();
    await page.locator('progress[value="100"]').waitFor();
    await button('Cerrar encuesta').click();
    await button('Confirmar cierre').click();
    await page.getByText('Cerrada · Versión 2', { exact: true }).waitFor();
    await tab.goto('about:blank');
    await tab.goto(link);
    await tab.getByText(/Esta encuesta no está disponible/).waitFor();
    assert.ok(await tab.evaluate(() => !localStorage.length && !sessionStorage.length));
    await button('Volver al estudio').click();
    assert.ok(await ownerStorageClean());
    assert.ok(!ownerTraffic.some(value => value.includes(secret)));
    assert.deepEqual(errors, []);
    console.log('PASS owner survey lifecycle, anonymous participation, lost response retry, aggregates and closure');
  } finally { await tab.close(); }
};

async function checkGaps(page, button, synthetic) {
  if (!synthetic) {
    // Separate studies avoid reusing decisions on the next viewport.
    await button('Nuevo estudio').click();
    await page.getByLabel('Idea de negocio').fill('Cafetería para análisis');
    await page.getByLabel('Objetivo').fill('Conocer hábitos y preferencias de compra');
    await button('Crear estudio').click();
  }
  await button('Brechas de información').click();
  await button('Evaluar evidencias').click();
  await page.getByRole('alert').filter({ hasText: /no está disponible/ }).waitFor();
  assert.equal(await button('Aceptar acción').count(), 0);
  await button('Actualizar análisis').click();
  await page.getByText('Hipótesis de público').waitFor();
  await page.getByText('Residentes de la zona', { exact: true }).waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  await button('Editar acción').click();
  assert.ok(await button('Volver al estudio').isDisabled());
  await page.getByLabel('Editar acción').fill('Consultar frecuencia de compra');
  await button('Guardar acción').click();
  await page.getByText('Consultar frecuencia de compra', { exact: true }).first().waitFor();
  await button('Aceptar acción').click();
  await button('Revisar propuesta de encuesta').click();
  await button('Usar propuesta de análisis').click();
  assert.equal(await page.getByLabel('Título de la encuesta').inputValue(), 'Hábitos de consumo en cafeterías');
  assert.equal(await page.getByLabel('Pregunta', { exact: true }).count(), 2);
  await button('Guardar borrador').click();
  await page.getByText('Borrador · Versión 1', { exact: true }).waitFor();
  assert.ok(await button('Aprobar versión').isDisabled());
  await button('Volver al análisis').click();
  await button('Iniciar acción').click();
  await button('Completar acción').click();
  await page.getByLabel('Resultado obtenido').fill('Cuestionario preparado, pendiente de aprobación.');
  await button('Confirmar resultado').click();
  await page.getByText(/Acción completada/).waitFor();
  assert.equal(await button('Revisar propuesta de encuesta').count(), 0);
  await button('Consultar esta versión').click();
  await page.getByText(/Acción completada/).waitFor();
  await button('Volver al estudio').click();
  console.log('PASS gap assessment, edited decision, optional MS-07 draft, completion and plan lookup');
}

async function run(browser, native, width) {
  const fixture = process.argv.includes('--synthetic') ? require('./fixtures/survey_gateway.cjs')() : null;
  const app = native ? (width < 800 ? 'https://localhost' : 'https://tauri.localhost') : 'https://web.example.test';
  const gateway = native ? 'https://gateway.example.test' : app;
  const folder = native ? '../.local/native-client/dist' : '../clients/web/dist';
  const page = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
  const reports = process.argv.includes('--reports');
  page.setDefaultTimeout(reports || process.argv.includes('--gaps') ? 25000 : 12000);
  const button = name => page.getByRole('button', { name, exact: true });
  const gaps = process.argv.includes('--gaps');
  let unavailable = true;
  await page.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname } = new URL(req.url());
    if (origin === app && (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname))) {
      const csp = require('../clients/desktop/src-tauri/tauri.conf.json').app.security.csp;
      return route.fulfill({ path: path.join(__dirname, folder, pathname === '/' ? 'index.html' : pathname),
        headers: native && pathname === '/' ? { 'Content-Security-Policy': csp } : {} });
    }
    const auth = origin === 'https://auth.example.test' && pathname.startsWith('/auth/v1/');
    const api = origin === gateway && pathname.startsWith('/api/v1/');
    if (!auth && !api) return route.abort();
    const port = auth ? process.env.PROVIDER_PORT : process.env.ACCOUNTS_PORT;
    if (!fixture && !/^\d+$/.test(port)) return route.abort();
    const headers = { 'access-control-allow-origin': app, 'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET, POST, OPTIONS' };
    if (req.method() === 'OPTIONS') return route.fulfill({ headers, status: 204 });
    // Exercise the unavailable gateway before allowing the owner to refresh.
    if (unavailable && pathname.endsWith(gaps ? '/analysis/gaps/assess' : '/surveys')) {
      unavailable = false;
      return route.fulfill({ status: 404, headers, json: {} });
    }
    return reply(route, fixture, port, headers);
  });
  try {
    await page.goto(app);
    await page.getByLabel('Correo electrónico').fill('owner0@example.test');
    await page.getByLabel('Contraseña', { exact: true }).fill(fixture ? 'synthetic-only' : process.env.SYNTHETIC_PASSWORD);
    await button('Iniciar sesión').click();
    if (reports) await require('./dashboard_reports.cjs')(page, button, Boolean(fixture));
    else if (gaps) await checkGaps(page, button, Boolean(fixture));
    else await module.exports(page, button, fixture);
    await button('Cerrar sesión').click();
    await button('Iniciar sesión').waitFor();
    console.log('PASS', fixture ? 'synthetic' : 'services', native ? 'native' : 'web', width);
  } finally { await page.close(); }
}

if (require.main === module) (async () => {
  const browser = await require('../clients/web/node_modules/playwright').chromium.launch();
  try {
    for (const [native, width] of [[false, 1280], [true, 390], [true, 1366]]) await run(browser, native, width);
  } finally { await browser.close(); }
})().catch(error => {
  // Browser errors can include navigation fragments or form values.
  const location = error.stack?.match(/dashboard_(?:surveys|reports)\.cjs:\d+:\d+/)?.[0];
  console.error('Dashboard browser test failed', error.name, location || '');
  process.exitCode = 1;
});
