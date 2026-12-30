import { defineConfig, loadEnv } from 'vite';
import { localOcr } from './localOcr.js';
import process from 'node:process';
import { resolve } from 'node:path';
import { resolveNativeAccountEndpoint } from './src/models/accountEndpoint.js';

export default defineConfig(({ mode }) => {
  if (mode === 'native') {
    const { VITE_API_ORIGIN } = loadEnv(mode, process.cwd());
    resolveNativeAccountEndpoint(VITE_API_ORIGIN);
  }
  return {
    plugins: [localOcr(mode === 'native')],
    oxc: { jsx: { runtime: 'automatic' } },
    server: { proxy: { '/api/': 'http://127.0.0.1:8080' } },
    test: {
      environment: 'jsdom', setupFiles: ['./src/testSetup.js'],
      outputFile: { junit: resolve(process.env.CI_JUNIT_DIR || '../../.local/ci/web/junit', 'vitest.xml') },
    },
  };
});
