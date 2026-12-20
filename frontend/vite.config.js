import { defineConfig } from 'vite';
import { resolve } from 'path';
import { createHash } from 'crypto';
import { readdirSync, readFileSync } from 'fs';

// Part of the cached URL of a library (src/utils/library.js): new file, new URL.
// Hashes the files that go into the JAR, so `npm run build:libs` must run first.
const LIB = resolve(__dirname, '../src/main/resources/static/lib');
const hash = (dir) => {
  const h = createHash('sha256');
  const files = readdirSync(resolve(LIB, dir), { recursive: true, withFileTypes: true })
    .filter((f) => f.isFile() && !f.name.startsWith('.'))
    .map((f) => resolve(f.parentPath || f.path, f.name))
    .sort();
  if (files.length === 0) throw new Error(`no files in ${dir}: run "npm run build:libs" first`);
  for (const f of files) h.update(f.slice(LIB.length)).update(readFileSync(f));
  return JSON.stringify('mdx' + h.digest('hex').slice(0, 16));
};

export default defineConfig({
  define: {
    __MERMAID_HASH__: hash('mermaid'),
    __KATEX_HASH__: hash('katex'),
  },
  build: {
    outDir: resolve(__dirname, '../src/main/resources/static/markdownx-enhancer'),
    emptyOutDir: true,
    rollupOptions: {
      input: resolve(__dirname, 'src/markdown-enhancer.js'),
      output: {
        entryFileNames: 'markdown-enhancer-min.js',
        assetFileNames: '[name][extname]',
        format: 'iife',
        inlineDynamicImports: true,
      },
    },
    minify: 'esbuild',
    sourcemap: false,
    copyPublicDir: false,
  },
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src'),
    },
  },
});
