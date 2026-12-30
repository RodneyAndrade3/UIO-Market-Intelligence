import { gunzipSync } from 'node:zlib';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';

const resolve = createRequire(import.meta.url).resolve;
const files = new Map([
  ['worker.min.js', 'tesseract.js/dist/worker.min.js'],
  ['tesseract-core-lstm.wasm.js', 'tesseract.js-core/tesseract-core-lstm.wasm.js'],
  ['spa.traineddata.gz', '@tesseract.js-data/spa/4.0.0_best_int/spa.traineddata.gz'],
]);

export const localOcr = (native) => ({
  name: 'local-spanish-ocr',
  configureServer(server) {
    server.middlewares.use('/ocr', (request, response, next) => {
      const source = files.get(request.url.slice(1));
      if (!source) return next();
      response.setHeader('Content-Type', source.endsWith('.js') ? 'text/javascript' : 'application/octet-stream');
      response.end(readFileSync(resolve(source)));
    });
  },
  generateBundle() {
    for (const [name, source] of files) {
      // Android unpacks .gz assets and strips the suffix. Keep the native URL identical on both platforms.
      const expand = native && name.endsWith('.gz');
      const data = readFileSync(resolve(source));
      this.emitFile({
        type: 'asset', fileName: 'ocr/' + (expand ? name.slice(0, -3) : name),
        source: expand ? gunzipSync(data) : data,
      });
    }
  },
});
