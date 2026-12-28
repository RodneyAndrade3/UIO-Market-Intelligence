// Only the bundled Android client can ask the system to create a document.
// Web and Windows keep their own save flow. No destination is supplied by JS.
export async function androidPdf(blob, host = globalThis) {
  const capacitor = host.Capacitor;
  if (host.location?.origin !== 'https://localhost' || capacitor?.getPlatform?.() !== 'android') {
    return null;
  }
  if (typeof capacitor.nativePromise !== 'function' || blob.type !== 'application/pdf' ||
      blob.size < 5 || blob.size > 20_000_000) throw new Error('PDF no disponible.');
  const send = (method, args = {}) => capacitor.nativePromise('UIOReport', method, args);
  const chunk = 48 * 1024;
  await send('begin', { size: blob.size });
  try {
    for (let offset = 0; offset < blob.size; offset += chunk) {
      const bytes = new Uint8Array(await blob.slice(offset, offset + chunk).arrayBuffer());
      let binary = '';
      for (let i = 0; i < bytes.length; i += 8192) {
        binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
      }
      await send('append', { offset, data: btoa(binary) });
    }
    const result = await send('save');
    if (result?.cancelled === true) return false;
    if (result?.saved !== true) throw new Error('No se pudo guardar el PDF.');
    return true;
  } catch (error) {
    await send('cancel').catch(() => {});
    throw error;
  }
}
