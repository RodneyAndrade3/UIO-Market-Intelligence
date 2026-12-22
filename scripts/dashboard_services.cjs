// Prebuilt web UI with local routing to the disposable provider and real MS-01.
// All credentials are synthetic and supplied only for the lifetime of this test.
const { chromium } = require('../clients/web/node_modules/playwright');
const assert = require('node:assert/strict');
const path = require('node:path');

(async () => {
  const browser = await chromium.launch();
  const page = await browser.newPage();
  page.setDefaultTimeout(12000);
  const button = name => page.getByRole('button', { name, exact: true });
  const app = 'https://web.example.test';
  const auth = 'https://auth.example.test';
  await page.route('**/*', async route => {
    const { origin, pathname, search } = new URL(route.request().url());
    if (origin === app && (pathname === '/' || /^\/assets\/[\w.-]+$/.test(pathname))) {
      return route.fulfill({ path: path.join(__dirname, '../clients/web/dist', pathname === '/' ? 'index.html' : pathname) });
    }
    const port = origin === auth && pathname.startsWith('/auth/v1/') ? process.env.PROVIDER_PORT
      : origin === app && pathname.startsWith('/api/v1/') ? process.env.ACCOUNTS_PORT : null;
    if (!port || !/^\d+$/.test(port)) return route.abort();
    const response = await route.fetch({ url: 'http://127.0.0.1:' + port + pathname + search, maxRedirects: 0 });
    await route.fulfill({ response, headers: { ...response.headers(), 'access-control-allow-origin': app } });
  });
  async function login(owner) {
    await page.getByLabel('Correo electrónico').fill('owner' + owner + '@example.test');
    await page.getByLabel('Contraseña', { exact: true }).fill(process.env.SYNTHETIC_PASSWORD);
    await button('Iniciar sesión').click();
    await page.getByRole('heading', { name: 'Synthetic cafe', exact: true }).waitFor();
  }
  try {
    await page.goto(app);
    await login(0);
    await button('Revisar 1 precio').click();
    await page.getByText(/Importe desconocido/).waitFor();
    await page.getByLabel('Motivo de la revisión').fill('Verificado sin importe observado');
    await button('Validar').click();
    await button('Buscar competidores').click();
    await page.getByRole('dialog').getByRole('button', { name: 'Buscar competidores' }).click();
    await button('Validar 2 locales').click();
    await page.getByLabel('Motivo de la revisión').fill('Se verificó la ubicación de prueba');
    await button('Validar').click();
    await button('Validar 1 local').waitFor();
    await button('Cerrar sesión').click();
    await login(1);
    await button('Buscar competidores').waitFor();
    assert.equal(await button('Validar 1 local').count(), 0);
    await button('Cerrar sesión').click();
    await login(0);
    await button('Validar 1 local').waitFor();
    assert.equal(await button('Revisar 1 precio').count(), 0);
    await button('Nuevo estudio').click();
    await page.getByLabel('Idea de negocio').fill('Cafetería nueva');
    await page.getByLabel('Objetivo').fill('Comparar precios');
    await button('Crear estudio').click();
    await page.getByRole('heading', { name: 'Cafetería nueva' }).waitFor();
    await button('Buscar competidores').waitFor();
    await button('Cerrar sesión').click();
    console.log('PASS dashboard authenticated discovery, price and place reviews, isolation, persistence and creation');
  } finally { await browser.close(); }
})().catch(error => { console.error(error.message); process.exitCode = 1; });
