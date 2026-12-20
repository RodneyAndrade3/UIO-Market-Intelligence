// Real Chromium, real web assets and services. No intercepted routes or injected sessions.
const { chromium } = require('../clients/web/node_modules/playwright');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const folder = process.env.FOUNDATION_OUTPUT;
(async () => {
  const browser = await chromium.launch({ headless: true, args: ['--no-sandbox'] });
  const context = await browser.newContext();
  const page = await context.newPage();
  const tests = [];
  const check = async (name, action) => {
    const start = Date.now();
    try { await action(); tests.push({ name, seconds: (Date.now() - start) / 1000 }); }
    catch (error) { tests.push({ name, failed: true }); throw error; }
  };
  try {
    let session;
    page.on('response', async response => {
      if (response.url().includes('/auth/v1/token') && response.ok()) session = await response.json();
    });
    await check('anonymous_login_and_invalid_credentials', async () => {
      await page.goto(process.env.FOUNDATION_WEB);
      await page.getByRole('heading', { name: 'Inicia sesión' }).waitFor();
      assert.equal(await page.getByRole('heading', { name: 'Mis estudios' }).count(), 0);
      await page.getByLabel('Correo electrónico').fill('owner0@example.test');
      await page.getByLabel('Contraseña', { exact: true }).fill('invalid-synthetic-password');
      await page.getByRole('button', { name: 'Iniciar sesión', exact: true }).click();
      await page.getByRole('alert').waitFor();
      await page.screenshot({ path: path.join(folder, 'login-denied.png') });
    });
    await check('signed_synthetic_login_and_existing_protected_view', async () => {
      await page.getByLabel('Contraseña', { exact: true }).fill(process.env.SYNTHETIC_PASSWORD);
      await page.getByRole('button', { name: 'Iniciar sesión', exact: true }).click();
      await page.getByRole('heading', { name: 'Mis estudios' }).waitFor();
      assert.ok(await page.getByText('Tu acceso está confirmado.').isVisible());
      assert.ok(await page.getByText('La creación de estudios estará disponible en el siguiente incremento.').isVisible());
      await page.screenshot({ path: path.join(folder, 'protected-view.png') });
    });
    await check('api_creation_after_browser_login_and_visible_local_notification', async () => {
      assert.ok(session?.access_token);
      const response = await context.request.post(process.env.FOUNDATION_WEB + '/api/v1/studies', {
        headers: { Authorization: 'Bearer ' + session.access_token, 'Idempotency-Key': 'browser-foundation' },
        data: JSON.parse(process.env.FOUNDATION_STUDY), timeout: 10000,
      });
      assert.equal(response.status(), 201, await response.text());
      const study = await response.json();
      fs.writeFileSync(path.join(folder, 'browser-study.json'), JSON.stringify({
        study, correlationId: response.headers()['x-correlation-id'], creationSurface: 'REST API after browser login',
      }, null, 2));
      const destination = await browser.newContext({ extraHTTPHeaders: { Authorization: 'Bearer ' + process.env.AUTOMATION_TOKEN } });
      const visible = await destination.newPage();
      const deadline = Date.now() + 120000;
      do {
        await visible.goto(process.env.FOUNDATION_DESTINATION);
        if ((await visible.locator('body').innerText()).includes('Synthetic internal study registration received')) break;
        await new Promise(resolve => setTimeout(resolve, 1000));
      } while (Date.now() < deadline);
      assert.ok((await visible.locator('body').innerText()).includes('Synthetic internal study registration received'));
      assert.equal(await visible.locator('p').count(), 1);
      fs.writeFileSync(path.join(folder, 'controlled-notifications.html'), await visible.content());
      await visible.screenshot({ path: path.join(folder, 'local-notification.png'), fullPage: true });
      await destination.close();
    });
    await check('sign_out_hides_protected_view', async () => {
      await page.getByRole('button', { name: 'Cerrar sesión', exact: true }).click();
      await page.getByRole('heading', { name: 'Inicia sesión' }).waitFor();
      assert.equal(await page.getByRole('heading', { name: 'Mis estudios' }).count(), 0);
    });
  } finally {
    fs.writeFileSync(path.join(folder, 'TEST-browser.xml'),
      `<testsuite name="foundation.chromium.synthetic-provider" tests="${tests.length}" failures="${tests.filter(t => t.failed).length}">` +
      tests.map(t => `<testcase classname="browser" name="${t.name}" time="${t.seconds || 0}">${t.failed ? '<failure message="Browser assertion failed; inspect runner output"/>' : ''}</testcase>`).join('') + '</testsuite>');
    await browser.close();
  }
})().catch(error => { console.error(error.message.replace(/Bearer\s+[^\s]+/g, 'Bearer [REDACTED]')); process.exitCode = 1; });
