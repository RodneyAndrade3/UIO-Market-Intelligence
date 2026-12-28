// No real credentials or external requests. --services uses the loopback audit fixture.
const assert = require('node:assert/strict');
const { randomUUID } = require('node:crypto');
const path = require('node:path');
const { chromium } = require('../clients/web/node_modules/playwright');
const services = process.argv.includes('--services');

async function check(browser, native, width) {
  const app = native ? (width < 800 ? 'https://localhost' : 'https://tauri.localhost') : 'https://web.example.test';
  const gateway = native ? 'https://gateway.example.test' : app;
  const folder = native ? '../.local/native-client/dist' : '../clients/web/dist';
  const page = await browser.newPage({ viewport: { width, height: 844 }, serviceWorkers: 'block' });
  page.setDefaultTimeout(12000);
  const button = name => page.getByRole('button', { name, exact: true });
  const field = page.getByLabel('Identificador del evento');
  const eventId = services ? process.env.AUDIT_EVENT : randomUUID();
  const accountId = randomUUID();
  const fact = { eventId, actorId: randomUUID(), action: 'READ', resourceKind: 'STUDY', resourceId: randomUUID(),
    result: 'SUCCESS', environment: 'LOCAL', occurredAt: '2026-12-01T10:00:00Z', correlationId: randomUUID() };
  let granted = false;
  let lookups = 0;
  let unavailable = true;
  let leaked = false;
  page.on('console', msg => { if (msg.text().includes(eventId)) leaked = true; });
  await page.route('**/*', async route => {
    const req = route.request();
    const { origin, pathname, search } = new URL(req.url());
    if (origin === app && (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname))) {
      const csp = require('../clients/desktop/src-tauri/tauri.conf.json').app.security.csp;
      return route.fulfill({ path: path.join(__dirname, folder, pathname === '/' ? 'index.html' : pathname),
        headers: native && pathname === '/' ? { 'Content-Security-Policy': csp } : {} });
    }
    const auth = origin === 'https://auth.example.test' && pathname.startsWith('/auth/v1/');
    if (!auth && (origin !== gateway || !pathname.startsWith('/api/v1/'))) return route.abort();
    const headers = { 'access-control-allow-origin': app, 'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET, POST, OPTIONS' };
    const send = (status, json = {}) => route.fulfill({ headers, status, json });
    if (req.method() === 'OPTIONS') return route.fulfill({ headers, status: 204 });
    if (pathname.startsWith('/api/v1/audit/')) {
      if (search || !req.headers().authorization || req.headers().referer || req.method() !== 'GET') leaked = true;
      if (pathname.includes('/events/')) lookups++;
    }
    if (services) {
      const port = auth ? process.env.PROVIDER_PORT : process.env.ACCOUNTS_PORT;
      if (!/^\d+$/.test(port)) return route.abort();
      const response = await route.fetch({ url: 'http://127.0.0.1:' + port + pathname + search, maxRedirects: 0 });
      return route.fulfill({ response, headers: { ...response.headers(), ...headers } });
    }
    if (auth) return send(200, pathname.endsWith('/token') ? {
      access_token: 'synthetic-access', refresh_token: 'synthetic-refresh', expires_in: 3600,
      token_type: 'bearer', user: { id: accountId },
    } : {});
    if (req.headers().authorization !== 'Bearer synthetic-access') return send(401);
    if (pathname === '/api/v1/account') return send(200, { accountId, roles: [width === 390 ? 'STUDY_OWNER' : 'ADMIN'] });
    if (pathname === '/api/v1/studies') return send(200, { studies: [], hasMore: false });
    if (pathname === '/api/v1/audit/access' && granted) return send(200, { available: true });
    if (pathname === '/api/v1/audit/events/' + eventId && granted) {
      if (unavailable) { unavailable = false; return send(503); }
      return send(200, fact);
    }
    return send(404);
  });
  async function login(i) {
    await page.getByLabel('Correo electrónico').fill('local' + i + '@example.test');
    await page.getByLabel('Contraseña', { exact: true }).fill(services ? process.env.SYNTHETIC_PASSWORD : 'test-only');
    await Promise.all([
      page.waitForResponse(resp => resp.url().endsWith('/audit/access') && resp.request().method() === 'GET'),
      button('Iniciar sesión').click(),
    ]);
  }
  async function logout() {
    await button('Cerrar sesión').click();
    await button('Iniciar sesión').waitFor();
    assert.equal(await page.getByText(eventId).count(), 0);
  }
  try {
    await page.goto(app);
    await login(1);
    assert.equal(await button('Consultar auditoría').count(), 0);
    await logout();
    granted = true;
    await login(0);
    await button('Consultar auditoría').click();
    await field.fill('invalid');
    await button('Consultar evento').click();
    await page.getByText(/Introduce el UUID/).waitFor();
    assert.equal(lookups, 0);
    await field.fill(randomUUID());
    await button('Consultar evento').click();
    await page.getByText(/Este evento no está disponible/).waitFor();
    await field.fill(eventId);
    if (!services) {
      await button('Consultar evento').click();
      await page.getByText(/No se pudo consultar/).waitFor();
    }
    await button('Consultar evento').click();
    await page.getByText(eventId, { exact: true }).waitFor();
    assert.ok(await page.evaluate(id => !JSON.stringify([localStorage, sessionStorage, location.href]).includes(id)
      && document.documentElement.scrollWidth <= innerWidth + 1, eventId));
    if (!services) {
      granted = false;
      await button('Consultar evento').click();
      await field.waitFor({ state: 'detached' });
      assert.equal(await button('Consultar auditoría').count(), 0);
      assert.equal(lookups, 3);
    }
    await logout();
    assert.ok(!leaked);
    console.log('PASS private audit access and lookup', services ? 'services' : 'synthetic', width);
  } finally { await page.close(); }
}

(async () => {
  const browser = await chromium.launch();
  try {
    for (const [native, width] of [[false, 1280], [true, 390], [true, 1366]]) await check(browser, native, width);
  } finally { await browser.close(); }
})().catch(error => {
  console.error('Audit browser test failed', error.name, error.stack?.match(/audit_browser\.cjs:\d+:\d+/)?.[0] || '');
  process.exitCode = 1;
});
