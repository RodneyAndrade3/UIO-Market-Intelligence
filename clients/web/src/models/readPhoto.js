export async function readPhoto(file, signal) {
  if (!/^image\/(png|jpeg|webp)$/.test(file.type) || file.size > 10 * 1024 * 1024) {
    throw new Error('Elige una foto JPEG, PNG o WebP de hasta 10 MB.');
  }
  const image = await createImageBitmap(file);
  const scale = Math.min(1, 2200 / Math.max(image.width, image.height));
  const canvas = document.createElement('canvas');
  canvas.width = Math.round(image.width * scale);
  canvas.height = Math.round(image.height * scale);
  const ctx = canvas.getContext('2d');
  ctx.fillStyle = 'white';
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.drawImage(image, 0, 0, canvas.width, canvas.height);
  image.close();
  const { createWorker } = await import('tesseract.js');
  const base = new URL('/ocr/', window.location.href).href;
  signal.throwIfAborted();
  const worker = await createWorker('spa', 1, {
    // Suppress the library's uncaught rethrow. The rejected job is handled by the capture dialog.
    errorHandler: () => {},
    workerPath: base + 'worker.min.js', workerBlobURL: false, langPath: base,
    corePath: base + 'tesseract-core-lstm.wasm.js', cacheMethod: 'none', gzip: import.meta.env.MODE !== 'native',
  });
  const stop = () => worker.terminate();
  signal.addEventListener('abort', stop, { once: true });
  try {
    signal.throwIfAborted();
    await worker.setParameters({ tessedit_pageseg_mode: '6' });
    const result = await worker.recognize(canvas);
    return result.data.text;
  } finally {
    signal.removeEventListener('abort', stop);
    await stop();
  }
}
