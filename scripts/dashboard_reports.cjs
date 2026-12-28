const assert = require('node:assert/strict');
const fs = require('node:fs/promises');

module.exports = async function checkReports(page, button, synthetic) {
  if (!synthetic) {
    await button('Nuevo estudio').click();
    await page.getByLabel('Idea de negocio').fill('Cafetería piloto');
    await page.getByLabel('Objetivo').fill('Estudiar preferencias de compra de café');
    await button('Crear estudio').click();
  }
  await button('Brechas de información').click();
  await button('Evaluar evidencias').click();
  await page.getByText('Hipótesis de público').waitFor();
  await button('Volver al estudio').click();
  await button('Informe privado').click();
  await button('Consultar último informe').click();
  await page.getByRole('alert').filter({ hasText: /No hay un informe/ }).waitFor();
  await button('Crear informe').click();
  await page.getByText('Borrador · Versión 1').waitFor();
  assert.equal(await button('Descargar PDF privado').count(), 0);
  await button('Editar notas').click();
  assert.ok(await button('Volver al estudio').isDisabled());
  await button('Añadir nota').click();
  await page.getByLabel('Texto de la nota').fill('Validar supuestos con los vecinos');
  await button('Guardar notas').click();
  await page.getByText('Borrador · Versión 2').waitFor();
  await page.getByText(/Validar supuestos con los vecinos/).waitFor();
  assert.ok(await button('Aprobar revisión').isDisabled());
  await page.getByLabel(/^Revisé esta versión/).check();
  await button('Aprobar revisión').click();
  await page.getByText('Revisado · Versión 2').waitFor();
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth + 1));
  const android = new URL(page.url()).origin === 'https://localhost';
  let unexpectedDownload = false;
  if (android) {
    page.on('download', () => { unexpectedDownload = true; });
    await page.evaluate(() => {
      let size, offset, attempt = 0;
      window.Capacitor = {
        getPlatform: () => 'android',
        async nativePromise(plugin, method, args) {
          if (plugin !== 'UIOReport') throw new Error();
          if (method === 'begin' && Object.keys(args).length === 1 && args.size > 4) {
            size = args.size;
            offset = 0;
          } else if (method === 'append' && Object.keys(args).length === 2 && args.offset === offset) {
            const block = atob(args.data);
            if (block.length > 49152 || (!offset && !block.startsWith('%PDF-'))) throw new Error();
            offset += block.length;
          } else if (method === 'save' && !Object.keys(args).length && offset === size) {
            if (++attempt === 1) return { cancelled: true };
            window.pickerSaved = true;
            return { saved: true };
          } else throw new Error();
        },
      };
    });
    await button('Descargar PDF privado').click();
    await page.getByText('Guardado cancelado.').waitFor();
    assert.equal(await button('Cancelar descarga').count(), 0);
  }
  const [download, request] = await Promise.all([android ? null : page.waitForEvent('download'),
    page.waitForRequest(req => req.url().endsWith('/download') && req.method() === 'POST'),
    button('Descargar PDF privado').click()]);
  try {
    const ticket = request.postDataJSON().ticket;
    assert.ok(ticket && !request.url().includes(ticket) && !JSON.stringify(request.headers()).includes(ticket));
    assert.ok(await page.evaluate(secret => !JSON.stringify([localStorage, sessionStorage, location.href]).includes(secret), ticket));
    if (android) {
      await page.waitForFunction(() => window.pickerSaved === true);
      assert.ok(!unexpectedDownload);
    } else {
      assert.equal(download.suggestedFilename(), 'informe-privado-v2.pdf');
      assert.ok((await fs.readFile(await download.path())).subarray(0, 5).toString() === '%PDF-');
    }
  } finally { await download?.delete(); }
  await page.getByLabel('Número de versión').fill('1');
  await button('Consultar versión').click();
  await page.getByText('Borrador · Versión 1').waitFor();
  await button('Consultar último informe').click();
  await page.getByText('Revisado · Versión 2').waitFor();
  await button('Volver al estudio').click();
  console.log('PASS report composition, edits, approval, private PDF and historical lookup');
};
