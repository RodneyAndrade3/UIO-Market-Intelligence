import { defineConfig } from 'vite';
import process from 'node:process';
import { resolve } from 'node:path';

export default defineConfig({
  oxc: { jsx: { runtime: 'automatic' } },
  server: { proxy: { '/api/': 'http://127.0.0.1:8080' } },
  test: {
    environment: 'jsdom', setupFiles: ['./src/testSetup.js'],
    outputFile: { junit: resolve(process.env.CI_JUNIT_DIR || '../../.local/ci/web/junit', 'vitest.xml') },
  },
});
