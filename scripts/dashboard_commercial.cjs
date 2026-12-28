// Run inside dashboard_services.cjs on a fresh synthetic study with one remaining review.
const assert = require('node:assert/strict');

module.exports = async function checkCommercial(page, button) {
  const dialog = page.getByRole('dialog');
  const field = name => dialog.getByLabel(name, { exact: true });
  async function submit(supplier = false) {
    await field(supplier ? 'Fuente' : 'Fuente o referencia').fill('Ejercicio de prueba');
    await field(supplier ? 'Atribución' : 'Autor o proveedor').fill('Fuente sintética');
    await field(supplier ? 'Permiso o licencia' : 'Licencia o permiso').fill('Solo para práctica');
    await field('Referencia de autorización').fill('Permiso de prueba');
    assert.ok(await button('Confirmar y publicar').isDisabled());
    await dialog.getByLabel(/Revisé/).check();
    await button('Confirmar y publicar').click();
    await dialog.waitFor({ state: 'hidden', timeout: 25000 }).catch(async error => {
      console.error(await dialog.getByRole('alert').allTextContents());
      throw error;
    });
  }

  await button('Validar 1 local').click();
  await field('Motivo de la revisión').fill('Segunda cafetería del piloto');
  await button('Validar').click();
  await button('Análisis de competencia').click();
  await button('Comparar precios').click();
  await button('Registrar precio').click();
  await field('Producto').fill('Capuchino');
  await field('Cantidad').fill('250');
  await dialog.getByRole('combobox', { name: 'Unidad' }).selectOption('ml');
  await field('Precio (USD)').fill('2,50');
  await dialog.getByRole('combobox', { name: 'Impuestos' }).selectOption('INCLUDED');
  await submit();
  await page.getByText('Mediana $2.50').waitFor();

  await button('Importar CSV').click();
  await dialog.getByRole('combobox', { name: 'Local verificado' }).selectOption({ index: 1 });
  const csv = 'product,presentation,quantity,unit,currency,amount,unknownReason,establishmentId,promotion,taxStatus\n' +
    'Capuchino,Taza,250,ml,USD,3.50,,,false,INCLUDED\nCapuchino,Vaso,200,ml,USD,,Sin importe,,false,UNKNOWN\n';
  await field('Elegir CSV').setInputFiles({ name: 'menu.csv', mimeType: 'text/csv', buffer: Buffer.from(csv) });
  await field('Motivo si falta el precio').waitFor();
  await submit();
  await page.getByText('Publicación confirmada. Precios registrados: 2.').waitFor();
  await page.getByRole('combobox', { name: 'Producto' }).selectOption({ label: 'Capuchino · 250 ml' });
  await page.getByText('Mediana $3.00').waitFor();
  await page.getByText(/2 locales · 2 observaciones/).waitFor();
  await page.getByText('Fuera del cálculo (1)').waitFor();
  await button('Volver a competencia').click();
  await button('Volver al estudio').click();
  await button('Proveedores y cotizaciones').click();
  for (const [name, amount] of [['Molino A', '10'], ['Molino B', '12']]) {
    await button('Registrar oferta').click();
    await field('Nombre del proveedor').fill(name);
    await field('Insumo').fill('Grano');
    await field('Ubicación').fill('Quito');
    await field('Cobertura').fill('Centro');
    await field('Precio por unidad (USD)').fill(amount);
    await field('Vigente hasta').fill('2099-12-31');
    await field('Entrega').fill('Retiro');
    await field('Condiciones de pago').fill('Contado');
    await submit(true);
    await button('Calcular costo con ' + name + ' · Grano').waitFor();
  }
  const averages = page.locator('.offers');
  await averages.getByText('2 proveedores', { exact: true }).waitFor();
  assert.match(await averages.innerText(), /11[,.]00/);
  assert.doesNotMatch(await averages.innerText(), /Molino/);
  await button('Calcular costo con Molino A · Grano').click();
  await page.getByLabel('Consumo por porción (kg)').fill('0,03');
  await page.getByLabel('Producto de venta').selectOption({ label: 'Capuchino · 250 ml' });
  await page.getByText(/10[.]0%/).waitFor();
  await button('Volver al estudio').click();
  console.log('PASS MS-04 source rights, manual and CSV publication, MS-05 and MS-06 comparisons and serving cost');
};
